package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Where the shard's changefeeds come from (slice 5 plan §6.2, §6.5; C-8, C-9): the log, kept for the feed window, and
 * the sequencer's published batches. A {@link Tap} is one feed's raw records, in log order: first those the log holds
 * from its start, then each batch as the sequencer publishes it.
 *
 * <p><b>The seam.</b> A tap is opened under this object's lock, which every published batch is handed in under
 * ({@link #applied}), after it is durable and applied. The tap replays the log up to the last record handed in before
 * it opened, and takes every later one live, so no record is in both or neither (the model's {@code feed_seam}). The
 * replay reads the log only when the tap's consumer asks, so the switch is as late as the consumer is.
 *
 * <p><b>The window.</b> This object pins the log ({@link VersionStore#logPin}) from the first segment whose newest
 * commit is younger than {@link FeedSettings#windowMicros}, and from any segment a tap still has to replay. Below the
 * pin the store deletes flushed segments; the newest commit there is the <em>floor</em>, and a tap from below the floor
 * is refused as too old, since the log no longer holds all that came after its start. After a restart the floor is
 * found again from the log kept: just below its oldest commit, or, if it holds none, what recovery reached.
 *
 * <p><b>Falling behind</b> (C-9). A tap holds at most {@link FeedSettings#buffer} changes taken live and not yet taken
 * by its consumer. One more and it is {@linkplain Tap#lost() lost}: it holds nothing more, and its consumer opens a new
 * one from where it had reached, from the log. The sequencer never waits.
 *
 * <p>Owns no thread. {@link #applied} and {@link #published} are the sequencer's; a tap is its consumer's; the pin is
 * asked by whoever deletes the log.
 */
public final class FeedLog {

    /** The commit records of the engine's own rows: no transaction's, and not in timestamp order with the rest. */
    static final long OWN = 0;

    private final VersionStore store;
    private final Supplier<Timestamp> watermark;
    private final LongSupplier nowMicros;
    private final FeedSettings settings;
    /** The segment the log was being written to as this opened: every one from it on is known from {@link #applied}. */
    private final long openedAt;

    private final Object lock = new Object();
    /** Guarded by {@code lock}: the newest transaction's commit in each segment, as far as known. */
    private final Map<Long, Timestamp> newest = new HashMap<>();
    /** Guarded by {@code lock}: the position of the last record handed in, or a position before all to come. */
    private LogPosition lastFed;
    /** Guarded by {@code lock}: the first segment this keeps. Never falls. */
    private long pinAt;
    /** Guarded by {@code lock}: every commit at or below it may be gone from the log. */
    private Timestamp floor;
    /** Guarded by {@code lock}: the taps taking batches live. */
    private final List<Tap> live = new ArrayList<>();
    /** Guarded by {@code lock}: the taps still replaying the log, each holding its next segment. */
    private final List<Tap> replaying = new ArrayList<>();
    /** Guarded by {@code lock}: how many batches have been published, for a consumer waiting for the next. */
    private long publishes;
    private volatile Runnable ready = () -> { };

    /**
     * Opens the feeds' source over {@code store}, as the shard opens: its log as recovery left it.
     *
     * @param watermark   the applied watermark: a tap's consumer gives nothing above it
     * @param nowMicros   physical time, which the window is measured in
     * @param recoveredTo what recovery reached: the floor if the log kept holds no commit
     */
    FeedLog(VersionStore store, Supplier<Timestamp> watermark, LongSupplier nowMicros, FeedSettings settings,
            Timestamp recoveredTo) throws IOException {
        this.store = store;
        this.watermark = watermark;
        this.nowMicros = nowMicros;
        this.settings = settings;
        this.openedAt = store.logSegment();
        this.lastFed = lastReplayed(store);
        List<Long> kept = store.logSegments();
        this.pinAt = kept.isEmpty() ? openedAt : kept.getFirst();
        if (pinAt <= 1) {
            floor = Timestamp.ZERO;               // nothing was ever deleted
        } else {
            Timestamp first = null;
            if (pinAt < openedAt) {
                for (LogRecord r : store.readLog(pinAt)) {
                    if (r.type() == LogFormat.COMMIT && r.commit().txnId() != OWN) {
                        first = r.commit().commitTs();
                        break;
                    }
                }
            }
            // Transactions' commits are logged in timestamp order: those deleted were all below the first kept.
            floor = first != null ? first.previous() : recoveredTo;
        }
        store.logPin(this::pin);
    }

    /**
     * Where the last record that recovery applied is: every one handed on later is after it. If it applied none, a
     * position before all that it held back, or all to come.
     */
    static LogPosition lastReplayed(VersionStore store) {
        List<LogRecord> applied = store.replayed();
        List<LogRecord> found = store.recovered().records();
        return !applied.isEmpty() ? applied.getLast().position()
                : new LogPosition(found.isEmpty() ? store.logSegment() : found.getFirst().position().segment(), 0);
    }

    /** What to call when a live tap has something new: a consumer that is not waiting in {@link Tap#await}. */
    public void onReady(Runnable ready) {
        this.ready = ready;
    }

    /** The applied watermark: what a consumer gives nothing above. */
    public Timestamp watermark() {
        return watermark.get();
    }

    /** Every commit at or below this may be gone from the log: a tap from below it is refused. */
    public Timestamp floor() {
        synchronized (lock) {
            return floor;
        }
    }

    /** The first log segment this keeps. */
    public long pinned() {
        synchronized (lock) {
            return pinAt;
        }
    }

    /** How many taps are open. */
    public int taps() {
        synchronized (lock) {
            return live.size();
        }
    }

    // ---- the sequencer's ----

    /** A published batch, durable and applied, in commit order, with where each was logged. */
    void applied(List<CommitRecord> records, List<LogPosition> positions) {
        synchronized (lock) {
            for (int i = 0; i < records.size(); i++) {
                CommitRecord r = records.get(i);
                LogPosition p = positions.get(i);
                if (r.txnId() != OWN) {
                    newest.merge(p.segment(), r.commitTs(), Timestamp::max);
                }
                if (p.compareTo(lastFed) > 0) {
                    lastFed = p;
                }
                if (live.isEmpty() || !relevant(r)) {
                    continue;
                }
                int changes = changes(r);
                for (int k = live.size() - 1; k >= 0; k--) {
                    Tap t = live.get(k);
                    if (!r.commitTs().isAfter(t.from)) {
                        continue;
                    }
                    t.queue.add(r);
                    t.held += changes;
                    if (t.held > settings.buffer()) {
                        t.lost = true;
                        t.queue.clear();
                        t.held = 0;
                        live.remove(k);
                    }
                }
            }
        }
    }

    /** After a publish, once reads at it are let through: wakes the consumers. */
    void published() {
        boolean any;
        synchronized (lock) {
            publishes++;
            lock.notifyAll();
            any = !live.isEmpty();
        }
        if (any) {
            ready.run();
        }
    }

    /** Whether a record may hold a change a feed gives, or a change of the catalog a feed decodes rows by. */
    static boolean relevant(CommitRecord r) {
        for (CommitRecord.Write w : r.writes()) {
            if (w.objectId() >= SystemObjects.FIRST_USER || catalog(w.objectId())) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code objectId} is one of the catalog's tables. */
    static boolean catalog(int objectId) {
        return objectId == SystemObjects.TABLE || objectId == SystemObjects.GRAPH
                || objectId == SystemObjects.EMBEDDING;
    }

    /** What a record counts against a buffer: its writes to tables and indexes of the user's. */
    private static int changes(CommitRecord r) {
        int n = 0;
        for (CommitRecord.Write w : r.writes()) {
            if (w.objectId() >= SystemObjects.FIRST_USER) {
                n++;
            }
        }
        return Math.max(n, 1);
    }

    // ---- the window ----

    /** The first segment to keep: the store's pin. Moves past each segment the window and every tap are done with. */
    private long pin() {
        synchronized (lock) {
            long limit = store.logSegment();
            for (Tap t : replaying) {
                limit = Math.min(limit, t.next);
            }
            long cutoff = nowMicros.getAsLong() - settings.windowMicros();
            while (pinAt < limit) {
                Timestamp n;
                try {
                    n = newestIn(pinAt);
                } catch (IOException e) {
                    break;                          // kept, and asked again at the next deletion
                }
                if (settings.windowMicros() > 0 && n.wallMicros() >= cutoff) {
                    break;
                }
                floor = Timestamp.max(floor, n);
                pinAt++;
            }
            return pinAt;
        }
    }

    /** Guarded by {@code lock}: the newest transaction's commit in segment {@code s}, reading it if not yet known. */
    private Timestamp newestIn(long s) throws IOException {
        Timestamp n = newest.get(s);
        if (n != null || s >= openedAt) {
            return n == null ? Timestamp.ZERO : n;
        }
        n = Timestamp.ZERO;
        for (LogRecord r : store.readLog(s)) {
            if (r.type() == LogFormat.COMMIT && r.commit().txnId() != OWN) {
                n = Timestamp.max(n, r.commit().commitTs());
            }
        }
        newest.put(s, n);
        return n;
    }

    // ---- taps ----

    /**
     * Opens a tap of the records committed after {@code from}.
     *
     * @throws EngineException if {@code from} is below the {@link #floor}: the log no longer holds all that came after
     */
    public Tap open(Timestamp from) {
        synchronized (lock) {
            if (from.isBefore(floor)) {
                throw new EngineException("feed too old: a feed from " + from + " needs the log from there, and the"
                        + " feed window keeps it only from " + floor);
            }
            Tap t = new Tap(from, lastFed, pinAt);
            live.add(t);
            replaying.add(t);
            return t;
        }
    }

    /**
     * One feed's raw records: those the log held from its start as it opened, then each batch published since, in log
     * order, each after {@link #from}. Taken by one consumer at a time.
     */
    public final class Tap implements AutoCloseable {

        final Timestamp from;
        /** The last record handed in before this opened: the replay ends there, and the live part begins after. */
        private final LogPosition seam;
        /** Guarded by {@code lock}: the next segment to replay; past the seam's once the replay is done. */
        private long next;
        /** Replayed and not yet taken. The consumer's. */
        private final ArrayDeque<CommitRecord> replayed = new ArrayDeque<>();
        /** Guarded by {@code lock}: taken live and not yet taken by the consumer. */
        private final ArrayDeque<CommitRecord> queue = new ArrayDeque<>();
        /** Guarded by {@code lock}: what {@link #queue} counts against the buffer. */
        private int held;
        /** Guarded by {@code lock}. */
        private boolean lost;
        private boolean closed;

        private Tap(Timestamp from, LogPosition seam, long first) {
            this.from = from;
            this.seam = seam;
            this.next = first;
        }

        /** The start: it holds only records committed after this. */
        public Timestamp from() {
            return from;
        }

        /** Whether it fell further behind than the buffer, and holds nothing more: open another from where it reached. */
        public boolean lost() {
            synchronized (lock) {
                return lost;
            }
        }

        /**
         * Takes up to {@code max} records in order, stopping before the first above {@code upTo}: those the log held
         * first, then those taken live. Empty if there are none now at or below {@code upTo}.
         *
         * @throws EngineException if a segment it must replay cannot be read
         */
        public List<CommitRecord> take(Timestamp upTo, int max) {
            List<CommitRecord> out = new ArrayList<>();
            while (out.size() < max) {
                if (!replayed.isEmpty()) {
                    if (replayed.peek().commitTs().isAfter(upTo)) {
                        return out;
                    }
                    out.add(replayed.poll());
                    continue;
                }
                long s;
                synchronized (lock) {
                    s = next;
                    if (s > seam.segment()) {
                        replaying.remove(this);
                        break;
                    }
                }
                replay(s);
                synchronized (lock) {
                    next = s + 1;
                }
            }
            synchronized (lock) {
                while (out.size() < max && !queue.isEmpty() && !queue.peek().commitTs().isAfter(upTo)) {
                    CommitRecord r = queue.poll();
                    held -= changes(r);
                    out.add(r);
                }
                if (queue.isEmpty()) {
                    held = 0;
                }
            }
            return out;
        }

        /** Reads segment {@code s} into the replay: its records at or before the seam, after the start. */
        private void replay(long s) {
            Timestamp known;
            synchronized (lock) {
                known = s < openedAt ? newest.get(s) : newest.getOrDefault(s, Timestamp.ZERO);
            }
            if (known != null && !known.isAfter(from) && s < seam.segment()) {
                return;                             // every commit in it is at or before the start
            }
            List<LogRecord> records;
            try {
                records = store.readLog(s);
            } catch (IOException e) {
                throw new EngineException("reading log segment " + s + " for a feed: " + e.getMessage(), e);
            }
            for (LogRecord r : records) {
                if (r.position().compareTo(seam) > 0) {
                    break;
                }
                if (r.type() != LogFormat.COMMIT) {
                    continue;
                }
                CommitRecord c = r.commit();
                if (c.commitTs().isAfter(from) && relevant(c)) {
                    replayed.add(c);
                }
            }
        }

        /**
         * Waits at most {@code nanos} for a publish after the {@code seen}th ({@link #publishes()}).
         *
         * @return whether one came
         */
        public boolean await(long seen, long nanos) {
            long until = System.nanoTime() + nanos;
            synchronized (lock) {
                while (publishes == seen && !closed) {
                    long left = until - System.nanoTime();
                    if (left <= 0) {
                        return false;
                    }
                    try {
                        lock.wait(Math.max(1, left / 1_000_000), 0);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new EngineException("interrupted waiting for a feed", e);
                    }
                }
                return true;
            }
        }

        /** How many batches have been published: what {@link #await} waits to see rise. */
        public long publishes() {
            synchronized (lock) {
                return publishes;
            }
        }

        @Override
        public void close() {
            synchronized (lock) {
                closed = true;
                live.remove(this);
                replaying.remove(this);
                queue.clear();
                lock.notifyAll();
            }
            replayed.clear();
        }
    }
}
