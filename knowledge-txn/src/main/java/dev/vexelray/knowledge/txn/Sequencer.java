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
 *       one past its deadline, {@code snapshot + X}, unless its transaction holds claims;</li>
 *   <li>sorts the rest by rank: a {@code COMMIT_PRIORITY} holder first, then the newer snapshot, the earlier proposed
 *       commit timestamp (a trusted one clamped to {@code max(stamp, now − δ)}), a trusted client over an untrusted
 *       one, the lower transaction id;</li>
 *   <li>validates in rank order: a commit that writes a key another transaction has claimed is refused
 *       ({@link Outcome.Claimed}), and one conflicts with any version committed after its snapshot on a key it writes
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
 * <p><b>Claims</b> (slice 6 plan §6.2). A priority transaction's claims are asked for, granted and released in the same
 * step, in rank order with the batch's commits, which makes a batch a sequence of the model's {@code prepare}s and
 * {@code claim}s. A commit accepted under claims releases them at once; one that is refused keeps them until its
 * transaction's {@link #release}. While its owner holds a claim a commit has no deadline, whatever flags it carries.
 *
 * <p><b>Reads.</b> A read at {@code T} is served only when {@code T} is at or below the clock, and below the timestamp
 * of every commit in flight that writes a key it covers (the model's {@code canServe}). Waiting for the clock alone is
 * not enough (the Lean counterexample {@code clock_wait_not_enough}). Commits that write nothing it covers cannot
 * change what it sees, so it does not wait for their force; and so a read served says nothing of another item
 * ({@code served_is_for_its_item}): each is served for itself, or its reader waits for the applied watermark
 * ({@link #awaitApplied}). Stamping and the readers' checks share one lock,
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

    /** What a step decides, with what ranks it. */
    public sealed interface Work permits CommitRequest, ClaimRequest, Release {

        boolean priority();

        /** The snapshot, or {@code null} for one not taken yet, which is newer than any. */
        Timestamp snapshot();

        Timestamp stamp();

        boolean trusted();

        long txnId();
    }

    /** A priority transaction's end: its claims go (the model's {@code release}). */
    record Release(long owner) implements Work {

        @Override
        public boolean priority() {
            return true;
        }

        @Override
        public Timestamp snapshot() {
            return null;
        }

        @Override
        public Timestamp stamp() {
            return Timestamp.ZERO;
        }

        @Override
        public boolean trusted() {
            return false;
        }

        @Override
        public long txnId() {
            return owner;
        }
    }

    /**
     * What a batch came to.
     *
     * @param commits each commit's outcome, in the order decided
     * @param grants  the answer to each request for claims, by the request itself
     */
    record Batch(List<Decided> commits, Map<ClaimRequest, ClaimRequest.Grant> grants) {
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

    /** How many expired keys a force deletes when it decides none ({@link #expired}). */
    static final int EXPIRED_AT_LEAST = 16;

    /** A commit stamped and waiting for the force; {@code seen} is its decided idempotency key's row, if any. */
    private record InFlight(CommitRequest request, Timestamp ts, CommitRecord.Write seen) {
    }

    /** Work queued for the next step, and who waits for it. */
    private sealed interface Submitted {
        Work work();

        CompletableFuture<?> answer();
    }

    private record SubmittedCommit(CommitRequest work, CompletableFuture<Outcome> answer) implements Submitted {
    }

    private record SubmittedClaim(ClaimRequest work, CompletableFuture<ClaimRequest.Grant> answer)
            implements Submitted {
    }

    private record SubmittedRelease(Release work, CompletableFuture<Void> answer) implements Submitted {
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
    /** Every decided key not yet deleted, in the order decided ({@link #remember}), so the oldest is first. */
    private final java.util.LinkedHashMap<String, Seen> seen = new java.util.LinkedHashMap<>();
    private final List<InFlight> inFlight = new ArrayList<>();
    private final Claims claims = new Claims();
    /** Whether anyone holds claims: set under the lock, read without it, so that writes cost nothing while nobody does. */
    private volatile boolean claiming;
    /** Owners whose release is queued: their claims refuse nothing more before a commit is judged. */
    private final java.util.Set<Long> ending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Whether claims were released since the last publish; the step's own. */
    private boolean freed;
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
        List<Map.Entry<String, Seen>> rows = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.IDEMPOTENCY, new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                ByteReader in = new ByteReader(c.value());
                try {
                    Timestamp time = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                    rows.add(Map.entry(idemId(c.key()), new Seen(time, readOutcome(in))));
                } catch (MalformedException | IllegalArgumentException e) {
                    throw new StoreCorruptedException("an $idempotency row: " + e.getMessage());
                }
            }
        }
        rows.sort(Comparator.comparing(e -> e.getValue().time));
        rows.forEach(e -> s.remember(e.getKey(), e.getValue()));
        return s;
    }

    /** Remembers how {@code idem} was decided, as the newest. */
    private void remember(String idem, Seen how) {
        seen.remove(idem);                  // a key decided again moves to the end
        seen.put(idem, how);
    }

    /**
     * Forgets up to {@code most} keys past their window, oldest first, and answers the deletions of their rows (slice 7
     * plan N-9), and no more than fit well within one record. A lookup already passes such a key over, so nothing is
     * answered differently. Forgotten here before the deletion is durable: after a crash the rows are found again, and
     * deleted again.
     */
    private List<CommitRecord.Write> expired(int most) {
        List<CommitRecord.Write> rows = new ArrayList<>();
        long bytes = 0;                     // a key may be nearly half a record, which its commit held twice
        Timestamp now = clock.current();
        for (java.util.Iterator<Map.Entry<String, Seen>> it = seen.entrySet().iterator();
                rows.size() < most && bytes < store.maxRecordBytes() / 4 && it.hasNext(); ) {
            Map.Entry<String, Seen> e = it.next();
            if (!now.isAfter(e.getValue().time.plusMicros(config.idempotencyMicros()))) {
                break;
            }
            rows.add(CommitRecord.Write.delete(SystemObjects.IDEMPOTENCY,
                    e.getKey().getBytes(StandardCharsets.ISO_8859_1)));
            bytes += e.getKey().length() + 8;
            it.remove();
        }
        return rows;
    }

    /** How many decided keys are remembered, expired ones not yet deleted among them. */
    int remembered() {
        lock.lock();
        try {
            return seen.size();
        } finally {
            lock.unlock();
        }
    }

    // ---- writing: anyone submits, the driver steps ----

    /** Queues a commit for the next step. The answer completes once the commit is decided and durable. */
    public CompletableFuture<Outcome> submit(CommitRequest request) {
        SubmittedCommit s = new SubmittedCommit(request, new CompletableFuture<>());
        enqueue(s);
        return s.answer;
    }

    /**
     * Queues a request for claims (the model's {@code claim}). The answer completes once everything decided before the
     * grant is durable and applied, so a snapshot then taken at the applied watermark sees all of it, and nothing it
     * claimed can change afterwards ({@code claim_then_snapshot}).
     */
    public CompletableFuture<ClaimRequest.Grant> claim(ClaimRequest request) {
        SubmittedClaim s = new SubmittedClaim(request, new CompletableFuture<>());
        enqueue(s);
        return s.answer;
    }

    /**
     * Queues the end of a priority transaction: once the answer completes, it holds no claims. Work of the same
     * transaction queued before this is decided first.
     */
    public CompletableFuture<Void> release(long owner) {
        ending.add(owner);
        SubmittedRelease s = new SubmittedRelease(new Release(owner), new CompletableFuture<>());
        enqueue(s);
        return s.answer;
    }

    /**
     * What an open transaction's writes would meet now: the claims of other owners than {@code owner} on their keys, or
     * {@code null} for none. Only a warning, so that a write fails early; a commit is judged again.
     */
    Outcome.Claimed claimed(long owner, List<CommitRecord.Write> writes) {
        if (!claiming) {
            return null;
        }
        List<String> rows = new ArrayList<>();
        Timestamp since = null;
        lock.lock();
        try {
            for (CommitRecord.Write w : writes) {
                Claims.InTheWay c = claims.inTheWay(owner, new ClaimRequest.Want(
                        new CommitRequest.KeyRead(w.objectId(), w.key()), ClaimRequest.Kind.WRITE), ending);
                if (c != null) {
                    rows.add(describer.describe(w.objectId(), w.key()));
                    since = earliest(since, c.since());
                }
            }
        } finally {
            lock.unlock();
        }
        return rows.isEmpty() ? null : new Outcome.Claimed(rows, since);
    }

    /** Those of {@code wants} that {@code owner}'s claims do not cover yet. */
    List<ClaimRequest.Want> uncovered(long owner, java.util.Collection<ClaimRequest.Want> wants) {
        lock.lock();
        try {
            return wants.stream().filter(w -> !claims.covers(owner, w)).toList();
        } finally {
            lock.unlock();
        }
    }

    private void release0(long owner) {
        freed |= claims.holding(owner);
        claims.release(owner);
        ending.remove(owner);
    }

    private void enqueue(Submitted s) {
        if (failed) {
            s.answer().completeExceptionally(new IOException("the sequencer has failed; reopen the shard"));
        } else {
            queue.add(s);
            queuedWake.run();
        }
    }

    /**
     * Decides a batch of what is queued, makes it durable, applies it and answers it.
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
        try {
            Batch decided = decide(batch.stream().map(Submitted::work).toList());
            publish();
            Map<CommitRequest, Outcome> outcomes = new IdentityHashMap<>();
            for (Decided d : decided.commits) {
                outcomes.put(d.request, d.outcome);
            }
            for (Submitted s : batch) {
                switch (s) {
                    case SubmittedCommit c -> c.answer.complete(outcomes.get(c.work));
                    case SubmittedClaim c -> c.answer.complete(decided.grants.get(c.work));
                    case SubmittedRelease e -> e.answer.complete(null);
                }
            }
            return true;
        } catch (IOException | RuntimeException e) {
            failed = true;
            for (Submitted s : batch) {
                s.answer().completeExceptionally(e);
            }
            for (Submitted s; (s = queue.poll()) != null; ) {
                s.answer().completeExceptionally(e);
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
        return decide(List.copyOf(batch)).commits;
    }

    /**
     * The same for a batch that may hold requests for claims and releases (the model's {@code claim} and
     * {@code release}, between {@code prepare}s), taken in rank order with the commits. A release comes before all of
     * them, unless the batch holds earlier work of its own transaction, and then after all of them.
     */
    Batch decide(List<Work> batch) throws IOException {
        lock.lock();
        try {
            Timestamp now = clock.now();
            List<Work> ranked = new ArrayList<>(batch.size());
            List<Long> last = new ArrayList<>();
            for (Work w : batch) {
                if (!(w instanceof Release(long owner))) {
                    ranked.add(w);
                } else if (ranked.stream().anyMatch(e -> owner(e) == owner)) {
                    last.add(owner);
                } else {
                    release0(owner);
                }
            }
            ranked.sort(rank(now));
            Map<CommitRequest.ObjectKey, Timestamp> accepted = new HashMap<>();
            List<Decided> decided = new ArrayList<>();
            Map<ClaimRequest, ClaimRequest.Grant> grants = new IdentityHashMap<>();
            for (Work w : ranked) {
                if (w instanceof ClaimRequest r) {
                    grants.put(r, grant(r, accepted));
                    continue;
                }
                CommitRequest c = (CommitRequest) w;
                String idem = c.idempotencyKey() == null ? null : idemId(c.idempotencyKey());
                Seen before = idem == null ? null : seen.get(idem);
                if (before != null && !now.isAfter(before.time.plusMicros(config.idempotencyMicros()))) {
                    decided.add(new Decided(c, new Outcome.Duplicate(before.outcome)));
                    continue;
                }
                Outcome o = judge(c, now, accepted);
                if (idem != null) {
                    remember(idem, new Seen(now, o));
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
            last.forEach(this::release0);
            claiming = !claims.isEmpty();
            return new Batch(decided, grants);
        } finally {
            lock.unlock();
        }
    }

    /**
     * How the commit with {@code idempotencyKey} ended, if it was decided within the window; else {@code null}. It may
     * not be durable until the applied watermark reaches now. For a commit refused before it gets here, which may be one
     * sent again.
     */
    Outcome decided(byte[] idempotencyKey) {
        lock.lock();
        try {
            Seen s = seen.get(idemId(idempotencyKey));
            return s == null || clock.current().isAfter(s.time.plusMicros(config.idempotencyMicros())) ? null : s.outcome;
        } finally {
            lock.unlock();
        }
    }

    /** The priority transaction that work belongs to; 0 for none. */
    private static long owner(Work w) {
        return switch (w) {
            case CommitRequest c -> c.owner();
            case ClaimRequest r -> r.owner();
            case Release(long owner) -> owner;
        };
    }

    /** Grants all of {@code r}'s claims, or none (the model's {@code grantable} and {@code grant}). */
    private ClaimRequest.Grant grant(ClaimRequest r, Map<CommitRequest.ObjectKey, Timestamp> accepted)
            throws IOException {
        List<String> rows = new ArrayList<>();
        Timestamp since = null;
        for (ClaimRequest.Want w : r.wants()) {
            Claims.InTheWay c = claims.inTheWay(r.owner(), w);
            if (c != null) {
                rows.add(describer.describe(object(w.item()), c.key()));
                since = earliest(since, c.since());
            }
        }
        if (!rows.isEmpty()) {
            return new ClaimRequest.Grant.Refused(new Outcome.Claimed(rows, since));
        }
        if (r.snapshot() != null) {
            Timestamp winner = null;
            for (ClaimRequest.Want w : r.wants()) {
                Timestamp newest = newest(w.item(), r.snapshot(), accepted);
                if (newest != null && newest.isAfter(r.snapshot())) {
                    rows.add(describe(w.item()));
                    winner = latest(winner, newest);
                }
            }
            if (!rows.isEmpty()) {
                return new ClaimRequest.Grant.Refused(new Outcome.Conflict(rows, winner));
            }
        }
        // The clock is at or above every timestamp given out so far, and a claim takes none itself.
        Timestamp at = clock.current();
        claims.grant(r.owner(), r.wants(), at);
        return new ClaimRequest.Grant.Granted(at);
    }

    private static int object(CommitRequest.ReadItem item) {
        return switch (item) {
            case CommitRequest.KeyRead k -> k.objectId();
            case CommitRequest.RangeRead r -> r.objectId();
        };
    }

    private String describe(CommitRequest.ReadItem item) {
        return switch (item) {
            case CommitRequest.KeyRead(int o, byte[] k) -> describer.describe(o, k);
            case CommitRequest.RangeRead r -> "the range from " + describer.describe(r.objectId(), r.from());
        };
    }

    /**
     * The newest version of anything {@code item} covers, if one is after {@code snapshot}: committed, in flight, or
     * accepted earlier in the batch. One at or below {@code snapshot} may be answered instead of {@code null}.
     */
    private Timestamp newest(CommitRequest.ReadItem item, Timestamp snapshot,
                             Map<CommitRequest.ObjectKey, Timestamp> accepted) throws IOException {
        return switch (item) {
            case CommitRequest.KeyRead(int o, byte[] key) -> {
                CommitRequest.ObjectKey k = new CommitRequest.ObjectKey(o, key);
                yield latest(store.newestTimestampAfter(o, key, snapshot),
                        latest(inFlightKeys.get(k), accepted.get(k)));
            }
            case CommitRequest.RangeRead r -> latest(store.newestTimestampInAfter(r.objectId(), r.from(), r.to(), snapshot),
                    latest(newestIn(inFlightKeys, r), newestIn(accepted, r)));
        };
    }

    private Outcome judge(CommitRequest c, Timestamp now, Map<CommitRequest.ObjectKey, Timestamp> accepted)
            throws IOException {
        if (!c.snapshot().plusMicros(config.deadlineMicros()).isAfter(now) && !claims.holding(c.owner())) {
            return new Outcome.DeadlineExceeded();
        }
        List<String> rows = new ArrayList<>();
        if (!claims.isEmpty()) {
            Timestamp since = null;
            for (CommitRecord.Write w : c.writes()) {
                Claims.InTheWay other = claims.claimed(c.owner(), w.objectId(), w.key());
                if (other != null) {
                    rows.add(describer.describe(w.objectId(), w.key()));
                    since = earliest(since, other.since());
                }
            }
            if (!rows.isEmpty()) {
                return new Outcome.Claimed(rows, since);
            }
        }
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
            Timestamp newest = latest(store.newestTimestampAfter(k.objectId(), k.key(), c.snapshot()),
                    latest(inFlightKeys.get(k), accepted.get(k)));
            if (newest != null && newest.isAfter(c.snapshot())) {
                rows.add(describer.describe(k.objectId(), k.key()));
                winner = latest(winner, newest);
            }
        }
        // A range guard (the model's guarded): any version in the range after the snapshot, committed, in flight or
        // accepted earlier in the batch.
        for (CommitRequest.RangeRead r : ranges) {
            Timestamp newest = newest(r, c.snapshot(), accepted);
            if (newest != null && newest.isAfter(c.snapshot())) {
                rows.add(describe(r));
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
        if (c.owner() != 0) {
            release0(c.owner());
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
    private Comparator<Work> rank(Timestamp now) {
        Timestamp clampFloor = config.rankClampMicros() == Long.MAX_VALUE ? Timestamp.ZERO
                : now.plusMicros(-config.rankClampMicros());
        return Comparator.<Work, Boolean>comparing(c -> !c.priority())
                .thenComparing(Work::snapshot, Comparator.nullsFirst(Comparator.reverseOrder()))
                .thenComparing(c -> c.trusted() ? Timestamp.max(c.stamp(), clampFloor) : c.stamp())
                .thenComparing(c -> !c.trusted())
                .thenComparingLong(Work::txnId);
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
        if (!records.isEmpty() || !own.isEmpty()) {
            // Only beside other work, so a shard with nothing to do forces nothing for this; and faster than keys are
            // decided, so what has expired always shrinks, but by little for a lone commit.
            int decided = seenRows.size();
            for (InFlight f : batch) {
                decided += f.seen == null ? 0 : 1;
            }
            List<CommitRecord.Write> expired;
            lock.lock();
            try {
                expired = expired(2 * decided + EXPIRED_AT_LEAST);
            } finally {
                lock.unlock();
            }
            if (!expired.isEmpty()) {
                // At the clock as it stands, so that nothing else is stamped differently for it. The keys' rows are at or
                // below it and earlier in the log, and a key decided again is later in both.
                records.add(new CommitRecord(0, clock.current(), null, expired));
            }
        }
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
        if (!records.isEmpty() || freed) {
            freed = false;              // an index build may wait for claims to go, as others wait for the watermark
            publishedWake.run();
        }
    }

    // ---- reading ----

    /**
     * Whether a read of anything at {@code at} may be served now (the model's {@code canRead}): it is at or below the
     * clock and below every timestamp in flight, so the applied watermark has reached it.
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
            if (!readable(item, at)) {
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
        await(item, at, timeout, unit);
    }

    /**
     * Waits until the applied watermark reaches {@code at}, so that a read of anything at {@code at} may be served: for a
     * reader of the store that does not name what it reads. It records nothing, so it is only for a reader whose commit
     * would be refused if what it read changed, by a guard or by writing it.
     *
     * @throws TimeoutException if the watermark does not reach {@code at} in time
     */
    public void awaitApplied(Timestamp at, long timeout, TimeUnit unit) throws InterruptedException, TimeoutException {
        await(null, at, timeout, unit);
    }

    private void await(CommitRequest.ReadItem item, Timestamp at, long timeout, TimeUnit unit)
            throws InterruptedException, TimeoutException {
        long nanos = unit.toNanos(timeout);
        lock.lock();
        try {
            if (at.isAfter(clock.current())) {
                clock.raise(at);
            }
            while (!(item == null ? readable(at) : readable(item, at))) {
                if (nanos <= 0) {
                    throw new TimeoutException("the commits at or below " + at + " have not all been applied");
                }
                nanos = published.awaitNanos(nanos);
            }
            if (item != null) {
                record(item, at);
            }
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

    /**
     * Whether no commit in flight at or below {@code at} writes what {@code item} covers. The idempotency keys' own rows
     * are left out: they are never read at a snapshot.
     */
    private boolean readable(CommitRequest.ReadItem item, Timestamp at) {
        if (at.isAfter(clock.current())) {
            return false;
        }
        for (InFlight f : inFlight) {
            if (at.isBefore(f.ts)) {
                continue;
            }
            for (CommitRecord.Write w : f.request.writes()) {
                if (item.covers(w.objectId(), w.key())) {
                    return false;
                }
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
                writeRows(out, winner, rows);
            }
            case Outcome.DeadlineExceeded d -> out.writeByte(3);
            case Outcome.ConstraintViolated(String what) -> {
                out.writeByte(4);
                byte[] b = what.getBytes(StandardCharsets.UTF_8);
                Varint.write(out, b.length);
                out.writeBytes(b);
            }
            case Outcome.Claimed(List<String> rows, Timestamp since) -> {
                out.writeByte(5);
                writeRows(out, since, rows);
            }
            case Outcome.Stale(List<String> rows) -> {
                out.writeByte(6);
                writeRows(out, Timestamp.ZERO, rows);
            }
            case Outcome.Duplicate(Outcome original) -> writeOutcome(out, original);
        }
    }

    private static void writeRows(ByteWriter out, Timestamp at, List<String> rows) {
        out.writeBytes(at.toBytes());
        Varint.write(out, rows.size());
        for (String r : rows) {
            byte[] b = r.getBytes(StandardCharsets.UTF_8);
            Varint.write(out, b.length);
            out.writeBytes(b);
        }
    }

    private static List<String> readRows(ByteReader in) {
        int n = Varint.readLength(in, in.remaining());
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            rows.add(new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8));
        }
        return rows;
    }

    private static Outcome readOutcome(ByteReader in) {
        int tag = in.readByte();
        return switch (tag) {
            case 1 -> new Outcome.Committed(Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0));
            case 2 -> {
                Timestamp winner = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                yield new Outcome.Conflict(readRows(in), winner);
            }
            case 3 -> new Outcome.DeadlineExceeded();
            case 4 -> new Outcome.ConstraintViolated(
                    new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8));
            case 5 -> {
                Timestamp since = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                yield new Outcome.Claimed(readRows(in), since);
            }
            case 6 -> {
                in.readBytes(Timestamp.BYTES);
                yield new Outcome.Stale(readRows(in));
            }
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

    private static Timestamp earliest(Timestamp a, Timestamp b) {
        return a == null || b.isBefore(a) ? b : a;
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
