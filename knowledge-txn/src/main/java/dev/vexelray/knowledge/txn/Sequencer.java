package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.index.UniqueCheck;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.TimestampCache;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The shard's single writer (slice 1 plan §7.5), and the executable model's sequencer in Java:
 * {@code proofs/KnowledgeProofs/Model.lean}'s {@code prepare}, {@code publish} and {@code canRead}, which the
 * differential tests run side by side with it. Each {@link #step()} takes a batch of submitted commits and:
 *
 * <ol>
 *   <li>answers a commit whose idempotency key was decided within the window with the recorded outcome, and refuses
 *       one past its deadline, {@code snapshot + X};</li>
 *   <li>sorts the rest by rank: a {@code COMMIT_PRIORITY} holder first, then the newer snapshot, the earlier proposed
 *       commit timestamp (a trusted one clamped to {@code max(stamp, now − δ)}), a trusted client over an untrusted
 *       one, the lower transaction id;</li>
 *   <li>validates in rank order: a commit conflicts with any version committed after its snapshot on a key it writes
 *       or guards, or in a range it guards, including versions in flight and accepted earlier in the batch;</li>
 *   <li>stamps each accepted commit above the clock, the trusted client's stamp, and the timestamp cache of every key
 *       it writes, so every commit timestamp is above the clock and the log stays in timestamp order;</li>
 *   <li>appends the accepted commits to the log and forces once (group commit), applies them, and only then answers,
 *       so an acknowledged commit is durable.</li>
 * </ol>
 *
 * Deciding an idempotency key records it at once, so a duplicate within one batch is answered like one from an
 * earlier batch (the model's reading). Decided keys are rows of {@code $idempotency}, written in the same force as
 * the batch, so deduplication survives a restart within the window.
 *
 * <p><b>Reads.</b> A read at {@code T} is served only when {@code T} is at or below the clock and below every
 * timestamp in flight ({@link #canRead}): the applied watermark has reached it. Waiting for the clock alone is not
 * enough (the Lean counterexample {@code clock_wait_not_enough}). Stamping and the readers' checks share one lock,
 * so no read can slip between a commit being stamped and its being registered in flight.
 */
public final class Sequencer {

    /** Names a key for a conflict report: table and row, or index and entry. */
    public interface Describer {
        String describe(int objectId, byte[] key);
    }

    /** A commit and its outcome, in the order decided. */
    public record Decided(CommitRequest request, Outcome outcome) {
    }

    /**
     * Something of the engine's own that rides in the sequencer's forces: the ID generator's reservations. Its rows
     * are written with the next batch, and it is told once they are durable.
     */
    public interface SystemWriter {

        /** Whether it has rows to write, so a step should force even with no commits. */
        boolean wants();

        /** The rows to write now; empty if none. */
        List<CommitRecord.Write> take();

        /** The rows {@link #take} gave are durable. */
        void durable();
    }

    private volatile SystemWriter systemWriter;
    /** Told each published batch after it is applied, before reads at it are let through (slice 4 plan §7.6). */
    private volatile java.util.function.BiConsumer<List<CommitRecord>, List<LogPosition>> applied;

    /** Sets what rides in the forces. */
    public void systemWriter(SystemWriter writer) {
        this.systemWriter = writer;
    }

    /** Several writers as one: each's rows in order, and each told when they are durable. */
    public static SystemWriter both(SystemWriter... writers) {
        List<SystemWriter> all = List.of(writers);
        return new SystemWriter() {
            @Override
            public boolean wants() {
                return all.stream().anyMatch(SystemWriter::wants);
            }

            @Override
            public List<CommitRecord.Write> take() {
                List<CommitRecord.Write> rows = new ArrayList<>();
                for (SystemWriter w : all) {
                    rows.addAll(w.take());
                }
                return rows;
            }

            @Override
            public void durable() {
                all.forEach(SystemWriter::durable);
            }
        };
    }

    /**
     * Sets what is told each published batch, in commit order, with each record's log position, after it is applied
     * and before reads at it.
     */
    public void applied(java.util.function.BiConsumer<List<CommitRecord>, List<LogPosition>> listener) {
        this.applied = listener;
    }

    private volatile Runnable queuedWake = () -> { };
    private volatile Runnable publishedWake = () -> { };

    /**
     * Sets what is told when work is queued for this sequencer's step, {@code queued}: after a commit or a backfill is
     * queued (slice R plan §6.1); and what is told after each publish, once reads at its timestamps are let through,
     * {@code published}: when work that waits for the applied watermark may go on. Each must not block.
     */
    public void wakeups(Runnable queued, Runnable published) {
        this.queuedWake = queued;
        this.publishedWake = published;
    }

    private record Seen(Timestamp time, Outcome outcome) {
    }

    /** A commit stamped and waiting for the force; {@code seen} is its decided idempotency key's row, if any. */
    private record InFlight(CommitRequest request, Timestamp ts, CommitRecord.Write seen) {
    }

    private record Submitted(CommitRequest request, CompletableFuture<Outcome> answer) {
    }

    private final VersionStore store;
    private final SequencerClock clock;
    private final SequencerConfig config;
    private final TimestampCache cache;
    private final Describer describer;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition published = lock.newCondition();
    private final ConcurrentLinkedQueue<Submitted> queue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Backfill> backfills = new ConcurrentLinkedQueue<>();

    /** A batch of an online build's entries, stamped {@code at}, and its progress row. */
    private record Backfill(List<CommitRecord.Write> entries, Timestamp at, CommitRecord.Write progress,
                            CompletableFuture<Void> durable) {
    }

    /**
     * Queues a batch of an online index build's entries (slice 2 plan §7.7) for the next step's force. The entries are
     * stamped {@code at}, the build's snapshot B, below the applied watermark: the one write that is not a commit, and
     * not validated. It is safe because no read below the index's publication reads it, and every row version after
     * B has its entries written by its own commit ({@code proofs/KnowledgeProofs/Backfill.lean}). The progress row,
     * one of the engine's own, is written at a fresh tick after them in the same force, so it is durable only if they
     * are; written again after a crash, the same entries at the same timestamp are the same versions.
     *
     * @return completes once both are durable and applied
     */
    public CompletableFuture<Void> backfill(List<CommitRecord.Write> entries, Timestamp at, CommitRecord.Write progress) {
        CompletableFuture<Void> durable = new CompletableFuture<>();
        if (failed) {
            durable.completeExceptionally(new IOException("the sequencer has failed; reopen the shard"));
        } else {
            backfills.add(new Backfill(List.copyOf(entries), at, progress, durable));
            queuedWake.run();
        }
        return durable;
    }
    private final Map<String, Seen> seen = new HashMap<>();
    private final List<InFlight> inFlight = new ArrayList<>();
    private final Map<CommitRequest.ObjectKey, Timestamp> inFlightKeys = new HashMap<>();
    private final List<CommitRecord.Write> unsavedSeen = new ArrayList<>();
    private final List<Timestamp> unsavedSeenAt = new ArrayList<>();
    private volatile boolean failed;

    private Sequencer(VersionStore store, SequencerClock clock, SequencerConfig config, Timestamp lowWater,
                      Describer describer) {
        this.store = store;
        this.clock = clock;
        this.config = config;
        this.cache = new TimestampCache(config.cacheCapacity(), lowWater);
        this.describer = describer;
    }

    /**
     * A sequencer over {@code store}, remembering the idempotency keys its {@code $idempotency} rows hold.
     *
     * @param lowWater every key's timestamp-cache value to start with: after a restart, at or above every read the
     *                 shard may have served before it
     */
    public static Sequencer open(VersionStore store, SequencerClock clock, SequencerConfig config, Timestamp lowWater,
                                 Describer describer) throws IOException {
        Sequencer s = new Sequencer(store, clock, config, lowWater, describer);
        try (VersionStore.Cursor c = store.scan(SystemObjects.IDEMPOTENCY, new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                ByteReader in = new ByteReader(c.value());
                try {
                    Timestamp time = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                    s.seen.put(idemId(c.key()), new Seen(time, readOutcome(in)));
                } catch (MalformedException | IllegalArgumentException e) {
                    throw new StoreCorruptedException("an $idempotency row: " + e.getMessage());
                }
            }
        }
        return s;
    }

    // ---- writing: anyone submits, the driver steps ----

    /** Queues a commit for the next step. The answer completes once the commit is decided and durable. */
    public CompletableFuture<Outcome> submit(CommitRequest request) {
        CompletableFuture<Outcome> answer = new CompletableFuture<>();
        if (failed) {
            answer.completeExceptionally(new IOException("the sequencer has failed; reopen the shard"));
        } else {
            queue.add(new Submitted(request, answer));
            queuedWake.run();
        }
        return answer;
    }

    /**
     * Decides a batch of the queued commits, makes it durable, applies it and answers it.
     *
     * @return whether there was anything to do
     */
    public boolean step() throws IOException {
        if (failed) {
            throw new IOException("the sequencer has failed; reopen the shard");
        }
        List<Submitted> batch = new ArrayList<>();
        for (Submitted s; batch.size() < config.maxBatch() && (s = queue.poll()) != null; ) {
            batch.add(s);
        }
        boolean pending;
        lock.lock();
        try {
            pending = !inFlight.isEmpty() || !unsavedSeen.isEmpty();
        } finally {
            lock.unlock();
        }
        SystemWriter w = systemWriter;
        pending |= w != null && w.wants();
        pending |= !backfills.isEmpty();
        if (batch.isEmpty() && !pending) {
            return false;
        }
        Map<CommitRequest, CompletableFuture<Outcome>> answers = new IdentityHashMap<>();
        for (Submitted s : batch) {
            answers.put(s.request, s.answer);
        }
        try {
            List<Decided> decided = prepare(batch.stream().map(Submitted::request).toList());
            publish();
            for (Decided d : decided) {
                answers.get(d.request).complete(d.outcome);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            failed = true;
            for (CompletableFuture<Outcome> a : answers.values()) {
                a.completeExceptionally(e);
            }
            for (Submitted s; (s = queue.poll()) != null; ) {
                s.answer.completeExceptionally(e);
            }
            for (Backfill b; (b = backfills.poll()) != null; ) {
                b.durable().completeExceptionally(e);
            }
            throw e;
        }
    }

    /**
     * Steps 1 to 4 (the model's {@code prepare}): decides {@code batch} and holds its accepted commits in flight,
     * stamped but not yet durable or visible.
     *
     * @return each commit's outcome, in rank order
     */
    public List<Decided> prepare(List<CommitRequest> batch) throws IOException {
        lock.lock();
        try {
            Timestamp now = clock.now();
            List<CommitRequest> ranked = new ArrayList<>(batch);
            ranked.sort(rank(now));
            Map<CommitRequest.ObjectKey, Timestamp> accepted = new HashMap<>();
            List<Decided> decided = new ArrayList<>();
            for (CommitRequest c : ranked) {
                String idem = c.idempotencyKey() == null ? null : idemId(c.idempotencyKey());
                Seen before = idem == null ? null : seen.get(idem);
                if (before != null && !now.isAfter(before.time.plusMicros(config.idempotencyMicros()))) {
                    decided.add(new Decided(c, new Outcome.Duplicate(before.outcome)));
                    continue;
                }
                Outcome o = judge(c, now, accepted);
                if (idem != null) {
                    seen.put(idem, new Seen(now, o));
                    CommitRecord.Write row = new CommitRecord.Write(SystemObjects.IDEMPOTENCY, c.idempotencyKey(),
                            seenRow(now, o));
                    if (o instanceof Outcome.Committed) {
                        // In the commit's own record, so the commit and its key survive a crash together.
                        InFlight f = inFlight.getLast();
                        inFlight.set(inFlight.size() - 1, new InFlight(f.request, f.ts, row));
                    } else {
                        unsavedSeen.add(row);
                        unsavedSeenAt.add(now);
                    }
                }
                decided.add(new Decided(c, o));
            }
            return decided;
        } finally {
            lock.unlock();
        }
    }

    private Outcome judge(CommitRequest c, Timestamp now, Map<CommitRequest.ObjectKey, Timestamp> accepted)
            throws IOException {
        if (!c.snapshot().plusMicros(config.deadlineMicros()).isAfter(now)) {
            return new Outcome.DeadlineExceeded();
        }
        List<String> rows = new ArrayList<>();
        Timestamp winner = null;
        List<CommitRequest.ObjectKey> keys = new ArrayList<>();
        for (CommitRecord.Write w : c.writes()) {
            keys.add(new CommitRequest.ObjectKey(w.objectId(), w.key()));
        }
        List<CommitRequest.RangeRead> ranges = new ArrayList<>();
        for (CommitRequest.ReadItem g : c.guards()) {
            switch (g) {
                case CommitRequest.KeyRead(int o, byte[] k) -> keys.add(new CommitRequest.ObjectKey(o, k));
                case CommitRequest.RangeRead r -> ranges.add(r);
            }
        }
        for (CommitRequest.ObjectKey k : keys) {
            Timestamp newest = latest(store.newestTimestamp(k.objectId(), k.key()),
                    latest(inFlightKeys.get(k), accepted.get(k)));
            if (newest != null && newest.isAfter(c.snapshot())) {
                rows.add(describer.describe(k.objectId(), k.key()));
                winner = latest(winner, newest);
            }
        }
        // A range guard (the model's guarded): any version in the range after the snapshot, committed, in flight or
        // accepted earlier in the batch.
        for (CommitRequest.RangeRead r : ranges) {
            Timestamp newest = store.newestTimestampIn(r.objectId(), r.from(), r.to());
            newest = latest(newest, newestIn(inFlightKeys, r));
            newest = latest(newest, newestIn(accepted, r));
            if (newest != null && newest.isAfter(c.snapshot())) {
                rows.add("the range from " + describer.describe(r.objectId(), r.from()));
                winner = latest(winner, newest);
            }
        }
        if (!rows.isEmpty()) {
            return new Outcome.Conflict(rows, winner);
        }
        for (UniqueCheck u : c.unique()) {
            if (collides(u, c)) {
                return new Outcome.ConstraintViolated(u.description());
            }
        }
        Timestamp ts = clock.tick();
        for (CommitRecord.Write w : c.writes()) {
            ts = Timestamp.max(ts, clock.above(cache.maxFor(cacheKey(w.objectId(), w.key()))));
        }
        if (c.trusted()) {
            ts = Timestamp.max(ts, c.stamp());
        }
        clock.raise(ts);
        inFlight.add(new InFlight(c, ts, null));
        for (CommitRecord.Write w : c.writes()) {
            CommitRequest.ObjectKey k = new CommitRequest.ObjectKey(w.objectId(), w.key());
            accepted.put(k, ts);
            inFlightKeys.put(k, latest(inFlightKeys.get(k), ts));
        }
        return new Outcome.Committed(ts);
    }

    /**
     * Whether, with {@code c} applied, a live entry other than {@code c}'s own would begin with the unique values: in
     * the store's newest versions, then changed by every commit in flight and accepted earlier in the batch, in order,
     * then by {@code c}'s own writes. The latest state, not {@code c}'s snapshot: a value taken after its snapshot
     * counts.
     */
    private boolean collides(UniqueCheck u, CommitRequest c) throws IOException {
        byte[] prefix = u.prefix();
        java.util.TreeSet<byte[]> live = new java.util.TreeSet<>(Arrays::compareUnsigned);
        try (VersionStore.Cursor cursor = store.scan(u.objectId(), prefix, Keys.prefixEnd(prefix), Timestamp.MAX)) {
            while (cursor.next()) {
                live.add(cursor.key());
            }
        }
        for (InFlight f : inFlight) {
            replay(live, f.request.writes(), u.objectId(), prefix);
        }
        replay(live, c.writes(), u.objectId(), prefix);
        live.remove(u.own());
        return !live.isEmpty();
    }

    private static void replay(java.util.TreeSet<byte[]> live, List<CommitRecord.Write> writes, int objectId,
                               byte[] prefix) {
        for (CommitRecord.Write w : writes) {
            if (w.objectId() == objectId && Keys.startsWith(w.key(), prefix)) {
                if (w.isTombstone()) {
                    live.remove(w.key());
                } else {
                    live.add(w.key());
                }
            }
        }
    }

    /**
     * The applied watermark: every commit at or below it is applied. Below the first timestamp in flight, and at or
     * below the clock.
     */
    public Timestamp appliedWatermark() {
        lock.lock();
        try {
            Timestamp w = clock.current();
            for (InFlight f : inFlight) {
                if (!f.ts.isAfter(w)) {
                    w = f.ts.previous();
                }
            }
            return w;
        } finally {
            lock.unlock();
        }
    }

    /** The rank as an ascending order (architecture.md §6.4), at batch time {@code now}. */
    private Comparator<CommitRequest> rank(Timestamp now) {
        Timestamp clampFloor = config.rankClampMicros() == Long.MAX_VALUE ? Timestamp.ZERO
                : now.plusMicros(-config.rankClampMicros());
        return Comparator.<CommitRequest, Boolean>comparing(c -> !c.priority())
                .thenComparing(CommitRequest::snapshot, Comparator.reverseOrder())
                .thenComparing(c -> c.trusted() ? Timestamp.max(c.stamp(), clampFloor) : c.stamp())
                .thenComparing(c -> !c.trusted())
                .thenComparingLong(CommitRequest::txnId);
    }

    /**
     * Step 5 (the model's {@code publish}): appends everything in flight and the idempotency keys decided to the log,
     * forces once, applies, and lets waiting reads through.
     */
    public void publish() throws IOException {
        List<InFlight> batch;
        List<CommitRecord.Write> seenRows;
        List<Timestamp> seenAt;
        lock.lock();
        try {
            batch = List.copyOf(inFlight);
            seenRows = List.copyOf(unsavedSeen);
            seenAt = List.copyOf(unsavedSeenAt);
        } finally {
            lock.unlock();
        }
        List<CommitRecord> records = new ArrayList<>();
        for (InFlight f : batch) {
            List<CommitRecord.Write> writes = f.request.writes();
            if (f.seen != null) {
                writes = new ArrayList<>(writes);
                writes.add(f.seen);
            }
            records.add(new CommitRecord(f.request.txnId(), f.ts, f.request.idempotencyKey(), writes));
        }
        // Decided keys, written at the time they were decided. They are the engine's own rows, never read at a
        // snapshot, so their versions need not sit above the clock.
        for (int i = 0; i < seenRows.size(); ) {
            Timestamp at = seenAt.get(i);
            List<CommitRecord.Write> same = new ArrayList<>();
            for (; i < seenRows.size() && seenAt.get(i).equals(at); i++) {
                same.add(seenRows.get(i));
            }
            records.add(new CommitRecord(0, at, null, same));
        }
        List<Backfill> filled = new ArrayList<>();
        for (Backfill b; (b = backfills.poll()) != null; ) {
            filled.add(b);
            if (!b.entries().isEmpty()) {
                records.add(new CommitRecord(0, b.at(), null, b.entries()));
            }
            records.add(new CommitRecord(0, clock.tick(), null, List.of(b.progress())));
        }
        SystemWriter writer = systemWriter;
        List<CommitRecord.Write> own = writer == null ? List.of() : writer.take();
        if (!own.isEmpty()) {
            // A fresh tick, so each write of a row of the engine's own lands above the last: the newest version is
            // always the latest write.
            records.add(new CommitRecord(0, clock.tick(), null, own));
        }
        if (!records.isEmpty()) {
            List<LogPosition> at = new ArrayList<>();
            for (CommitRecord r : records) {
                at.add(store.append(r));
            }
            store.force();
            for (int i = 0; i < records.size(); i++) {
                store.apply(records.get(i), at.get(i));
            }
            java.util.function.BiConsumer<List<CommitRecord>, List<LogPosition>> listener = applied;
            if (listener != null) {
                listener.accept(records, at);
            }
        }
        if (!own.isEmpty()) {
            writer.durable();
        }
        for (Backfill b : filled) {
            b.durable().complete(null);
        }
        lock.lock();
        try {
            inFlight.subList(0, batch.size()).clear();
            unsavedSeen.subList(0, seenRows.size()).clear();
            unsavedSeenAt.subList(0, seenAt.size()).clear();
            inFlightKeys.clear();
            for (InFlight f : inFlight) {
                for (CommitRecord.Write w : f.request.writes()) {
                    CommitRequest.ObjectKey k = new CommitRequest.ObjectKey(w.objectId(), w.key());
                    inFlightKeys.put(k, latest(inFlightKeys.get(k), f.ts));
                }
            }
            published.signalAll();
        } finally {
            lock.unlock();
        }
        if (!records.isEmpty()) {
            publishedWake.run();
        }
    }

    // ---- reading ----

    /**
     * Whether a read at {@code at} may be served now (the model's {@code canRead}): it is at or below the clock and
     * below every timestamp in flight.
     */
    public boolean canRead(Timestamp at) {
        lock.lock();
        try {
            return readable(at);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Serves a read of {@code item} at {@code at} if it may be served now, recording it in the timestamp cache; the
     * caller then reads the store. The model's {@code serve}.
     *
     * @return whether it was served
     */
    public boolean tryServe(CommitRequest.ReadItem item, Timestamp at) {
        lock.lock();
        try {
            if (!readable(at)) {
                return false;
            }
            record(item, at);
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits until a read at {@code at} may be served, then records it. A snapshot above the clock first moves the
     * clock up to it, which is refused if it is more than {@code max_offset} ahead of physical time.
     *
     * @throws TimeoutException if the watermark does not reach {@code at} in time
     */
    public void serve(CommitRequest.ReadItem item, Timestamp at, long timeout, TimeUnit unit)
            throws InterruptedException, TimeoutException {
        long nanos = unit.toNanos(timeout);
        lock.lock();
        try {
            if (at.isAfter(clock.current())) {
                clock.raise(at);
            }
            while (!readable(at)) {
                if (nanos <= 0) {
                    throw new TimeoutException("the applied watermark has not reached " + at);
                }
                nanos = published.awaitNanos(nanos);
            }
            record(item, at);
        } finally {
            lock.unlock();
        }
    }

    private boolean readable(Timestamp at) {
        if (at.isAfter(clock.current())) {
            return false;
        }
        for (InFlight f : inFlight) {
            if (!at.isBefore(f.ts)) {
                return false;
            }
        }
        return true;
    }

    private void record(CommitRequest.ReadItem item, Timestamp at) {
        switch (item) {
            case CommitRequest.KeyRead(int o, byte[] k) -> cache.recordRead(cacheKey(o, k), at);
            case CommitRequest.RangeRead(int o, byte[] from, byte[] to) ->
                    cache.recordRange(cacheKey(o, from), to == null ? objectEnd(o) : cacheKey(o, to), at);
        }
    }

    // ---- encodings ----

    /** A key in the timestamp cache: the object id, 4 bytes big-endian, then the key. Ordered as the store is. */
    static byte[] cacheKey(int objectId, byte[] key) {
        byte[] out = new byte[4 + key.length];
        out[0] = (byte) (objectId >>> 24);
        out[1] = (byte) (objectId >>> 16);
        out[2] = (byte) (objectId >>> 8);
        out[3] = (byte) objectId;
        System.arraycopy(key, 0, out, 4, key.length);
        return out;
    }

    private static byte[] objectEnd(int objectId) {
        return cacheKey(objectId + 1, new byte[0]);
    }

    private static String idemId(byte[] key) {
        return new String(key, StandardCharsets.ISO_8859_1);
    }

    private static byte[] seenRow(Timestamp time, Outcome o) {
        ByteWriter out = new ByteWriter();
        out.writeBytes(time.toBytes());
        writeOutcome(out, o);
        return out.toByteArray();
    }

    private static void writeOutcome(ByteWriter out, Outcome o) {
        switch (o) {
            case Outcome.Committed(Timestamp ts) -> {
                out.writeByte(1);
                out.writeBytes(ts.toBytes());
            }
            case Outcome.Conflict(List<String> rows, Timestamp winner) -> {
                out.writeByte(2);
                out.writeBytes(winner.toBytes());
                Varint.write(out, rows.size());
                for (String r : rows) {
                    byte[] b = r.getBytes(StandardCharsets.UTF_8);
                    Varint.write(out, b.length);
                    out.writeBytes(b);
                }
            }
            case Outcome.DeadlineExceeded d -> out.writeByte(3);
            case Outcome.ConstraintViolated(String what) -> {
                out.writeByte(4);
                byte[] b = what.getBytes(StandardCharsets.UTF_8);
                Varint.write(out, b.length);
                out.writeBytes(b);
            }
            case Outcome.Duplicate(Outcome original) -> writeOutcome(out, original);
        }
    }

    private static Outcome readOutcome(ByteReader in) {
        int tag = in.readByte();
        return switch (tag) {
            case 1 -> new Outcome.Committed(Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0));
            case 2 -> {
                Timestamp winner = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                int n = Varint.readLength(in, in.remaining());
                List<String> rows = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    rows.add(new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8));
                }
                yield new Outcome.Conflict(rows, winner);
            }
            case 3 -> new Outcome.DeadlineExceeded();
            case 4 -> new Outcome.ConstraintViolated(
                    new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8));
            default -> throw new MalformedException("outcome tag " + tag);
        };
    }

    private static Timestamp newestIn(Map<CommitRequest.ObjectKey, Timestamp> written, CommitRequest.RangeRead r) {
        Timestamp newest = null;
        for (Map.Entry<CommitRequest.ObjectKey, Timestamp> e : written.entrySet()) {
            if (r.covers(e.getKey().objectId(), e.getKey().key())) {
                newest = latest(newest, e.getValue());
            }
        }
        return newest;
    }

    private static Timestamp latest(Timestamp a, Timestamp b) {
        return a == null ? b : b == null ? a : Timestamp.max(a, b);
    }

    /** A describer that names keys by object id and hex, for when nothing better is known. */
    public static String describeRaw(int objectId, byte[] key) {
        StringBuilder s = new StringBuilder().append(objectId).append(':');
        for (byte b : key) {
            s.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return s.toString();
    }

    /** Whether the timestamp cache has dropped entries: for tests. */
    Timestamp cacheLowWater() {
        return cache.lowWater();
    }

    @Override
    public String toString() {
        return "Sequencer" + Arrays.asList(inFlight.size(), queue.size());
    }
}
