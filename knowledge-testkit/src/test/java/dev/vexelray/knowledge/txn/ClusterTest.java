package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.testkit.SimulatedNetwork;
import dev.vexelray.knowledge.time.PhysicalClock;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.9 and item 3: whole shards as replicas, three or five of them, each on a disk that can lose power at any
 * write, with a clock of its own within {@code max_offset} of the others', and links that lose, delay, repeat, reorder and
 * part. Clients raise counters, a few at a time, at whichever replica leads, and send again under the same key what they
 * had no answer to. Everything runs on one thread from one seed, so a seed that fails fails again.
 *
 * <p><b>As it runs:</b> every replica applies the same records, one leader leads a term, a read at a leader sees every
 * commit acknowledged before it began, and no commit is applied below a watermark a replica gave before. <b>At the end</b> the faults stop and the cluster must work again; then every
 * acknowledged commit is in the log once, commit timestamps rise along it, no counter lost an update, each read saw
 * exactly what the log says was there at its snapshot, and every replica's store holds the same versions.
 *
 * <p>{@code -Dknowledge.cluster.seeds} sets how many seeds; {@code -Dknowledge.cluster.seed} runs one.
 */
final class ClusterTest {

    /** What is wrong with a replica. */
    enum Fault {
        NONE,
        /** A new leader waits for no lease, and takes nothing to have been read. */
        LEASE_IGNORED,
        /** It waits for the lease by its own clock alone, which may be ahead of the old leader's. */
        OFFSET_IGNORED,
        /** A new leader decides before it has applied all that it inherited. */
        DECIDES_EARLY
    }

    static final class Violation extends RuntimeException {
        Violation(String what) {
            super(what);
        }

        Violation(String what, Throwable cause) {
            super(what, cause);
        }
    }

    static final long T0 = 1_800_000_000_000_000L;
    static final int COUNTERS = 8;
    static final TableDef COUNTER = TableDef.builder("counter").column("n", ColumnType.INT8).notNull().build();
    static final TableDef MARK = TableDef.builder("mark").column("work", ColumnType.INT8).notNull().build();
    static final UUID FORMING = new UUID(7, 4);

    /** What happened in all runs, to show that they were not idle. */
    static final class Tally {
        long acknowledged;
        long doubted;
        long found;
        long conflicts;
        long reads;
        long leads;
        long crashes;
        long copies;
        long refused;
        long handed;
        long resumed;

        @Override
        public String toString() {
            return acknowledged + " commits acknowledged, " + doubted + " in doubt, " + found
                    + " of them found by their key, " + conflicts + " conflicts, " + reads + " reads, " + leads
                    + " times a replica led, " + handed + " told to hand over, of which " + resumed + " led on, " + crashes + " crashes, " + copies + " copies put in place, " + refused
                    + " refused without doubt";
        }
    }

    /** A disk with two tables and the counters, as a single shard left it, and that shard's whole log. */
    record Start(Map<String, byte[]> files, List<LogRecord> log, List<Id> counters, int counterTable, int markTable) {

        static Start make() throws IOException {
            FaultyFileIO io = new FaultyFileIO();
            long[] now = {T0 - 10_000_000};
            Shard s = Shard.open(io, ShardSettings.defaults().with((PhysicalClock) () -> now[0]++));
            run(s, () -> s.ddl(Ddl.createTable(COUNTER)));
            run(s, () -> s.ddl(Ddl.createTable(MARK)));
            List<Id> ids = new ArrayList<>();
            run(s, () -> {
                try (Txn t = s.begin(TxnOptions.snapshot())) {
                    for (int i = 0; i < COUNTERS; i++) {
                        ids.add(t.insert("counter", Row.of(0L)));
                    }
                    return t.commit(CommitOptions.none());
                }
            });
            int counter = s.catalogTable("counter").orElseThrow().id();
            int mark = s.catalogTable("mark").orElseThrow().id();
            List<LogRecord> log = new ArrayList<>();
            for (long segment : s.store.logSegments()) {
                log.addAll(s.store.readLog(segment));
            }
            s.close();
            Map<String, byte[]> files = new TreeMap<>();
            for (String name : io.list()) {
                files.put(name, io.readAll(name));
            }
            return new Start(files, log, ids, counter, mark);
        }

        private static void run(Shard s, java.util.function.Supplier<Outcome> call) throws IOException {
            CompletableFuture<Outcome> f = CompletableFuture.supplyAsync(call);
            while (!f.isDone()) {
                for (Step x : s.steps()) {
                    if (!x.name().equals(Step.FLUSHER)) {
                        x.step();
                    }
                }
            }
            assertTrue(f.join().committed());
        }

        FaultyFileIO disk(List<Integer> members, int self) throws IOException {
            FaultyFileIO io = new FaultyFileIO();
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                try (AppendFile a = io.create(f.getKey())) {
                    a.append(f.getValue());
                    a.force();
                }
            }
            VersionStore.form(io, new Replicas(FORMING, members, self));
            io.syncDirectory();
            return io;
        }
    }

    /** One client's piece of work: raise some counters and leave a mark, once, however often it is sent. */
    static final class Work {
        final long id;
        final byte[] key;
        final List<Integer> counters;
        /** Where it is now; {@code null} while it is to be begun (again). */
        Node at;
        Txn txn;
        CompletableFuture<Outcome> answer;
        long commitAt;
        boolean doubted;

        Work(long id, List<Integer> counters) {
            this.id = id;
            this.key = ByteBuffer.allocate(8).putLong(id).array();
            this.counters = counters;
        }

        void drop() {
            at = null;
            txn = null;
            answer = null;
        }
    }

    /** A counter as read at a snapshot. */
    record Read(int counter, Timestamp at, long value, int replica) {
    }

    /** One replica and its host. */
    static final class Node {
        /** The term in which it was told to hand over, and may lead again; 0 if none. */
        long handedIn;
        final int id;
        FaultyFileIO io;
        final long offset;
        Shard shard;
        long checked;
        /** The applied watermark it gave when it had applied {@link #checked}: no commit after that may be below it. */
        Timestamp promised;
        boolean led;
        long downUntil;
        long pausedUntil;
        /** Its replicator hangs until then, on a slow disk say, while its other steps and its clients go on. */
        long stuckUntil;
        /** Until then clients only read at it. A leader that is written to learns by that that it has lost the others. */
        long readUntil;
        final List<PeerMessage> inbox = new ArrayList<>();
        final Set<String> woken = new TreeSet<>();

        Node(int id, FaultyFileIO io, long offset) {
            this.id = id;
            this.io = io;
            this.offset = offset;
        }

        @Override
        public String toString() {
            return shard == null ? id + " is down" : id + " " + shard.replica.role() + " in term " + shard.replica.term()
                    + " of " + shard.replica.leader() + (shard.leads() ? ", leading" : "") + ", applied "
                    + shard.store.appliedIndex() + " of " + shard.store.lastIndex();
        }
    }

    static final class Cluster {
        final Random r;
        final Fault fault;
        final Tally tally;
        final Start start;
        final SimulatedNetwork<PeerMessage> net;
        final List<Integer> members;
        final Map<Integer, Node> nodes = new TreeMap<>();
        final ShardSettings settings;
        long time;
        boolean faulty = true;
        long works;
        int acknowledged;
        final List<Work> open = new ArrayList<>();

        /** The log as committed, from index 1. */
        final List<LogRecord> truth;
        final Map<Long, Integer> leaders = new HashMap<>();
        final Map<Long, Timestamp> answered = new HashMap<>();
        /** Work refused without doubt and given up. */
        final Set<Long> refused = new HashSet<>();
        final List<Read> reads = new ArrayList<>();
        Timestamp newestAnswer = Timestamp.ZERO;

        Cluster(long seed, Fault fault, Tally tally, Start start) throws IOException {
            r = new Random(seed * 0x9E3779B97F4A7C15L + 1);
            this.fault = fault;
            this.tally = tally;
            this.start = start;
            this.truth = new ArrayList<>(start.log());
            net = new SimulatedNetwork<>(r);
            members = IntStream.rangeClosed(1, r.nextInt(3) == 0 ? 5 : 3).boxed().toList();
            boolean quick = r.nextInt(3) != 0;
            ReplicaSettings replica = new ReplicaSettings(quick ? 400_000 : 3_000_000, 1 + r.nextInt(8),
                    r.nextInt(20_000), quick ? 30 : 100, quick ? 150 : 1_000, quick ? 300 : 2_000);
            SequencerConfig d = SequencerConfig.DEFAULT;
            settings = ShardSettings.defaults().with(replica).withWait(1)
                    .with(new SequencerConfig(d.deadlineMicros(), d.idempotencyMicros(), d.rankClampMicros(),
                            r.nextBoolean() ? 1 + r.nextInt(3) : d.maxBatch(), d.cacheCapacity()))
                    .with(new FeedSettings(0, 100))
                    .with(new StoreConfig(new LogConfig(1_000 + r.nextInt(4_000), 1 << 20), 1_000 + r.nextInt(8_000), 512,
                            3, 2.0, 5));
            net.faults(r.nextInt(4) == 0 ? 0 : r.nextDouble() * 0.15, r.nextDouble() * 0.1, r.nextDouble() * 0.1,
                    1 + r.nextInt(10), 1 + r.nextInt(1_000));
            for (int i : members) {
                int offset = r.nextInt(500_000);
                Node n = new Node(i, start.disk(members, i), r.nextBoolean() ? offset : r.nextBoolean() ? 0 : 499_999);
                nodes.put(i, n);
                open(n);
            }
        }

        void open(Node n) throws IOException {
            PhysicalClock clock = () -> T0 + n.offset + time * 1_000;
            ShardSettings own = settings.with(clock);
            long seed = r.nextLong();
            n.inbox.clear();
            n.woken.clear();
            n.led = false;
            n.handedIn = 0;
            n.shard = Shard.openReplica(n.io, own, n.woken::add, (store, host) ->
                    new Replica(store, own, m -> net.send(time, m.from(), m.to(), m), late(n, host), Timestamp.ZERO,
                            () -> time, seed) {
                        @Override
                        boolean inherited() {
                            return fault == Fault.DECIDES_EARLY || super.inherited();
                        }

                        @Override
                        long clearAt() {
                            return switch (fault) {
                                case LEASE_IGNORED -> 0;
                                case OFFSET_IGNORED -> super.clearAt() - own.maxOffsetMicros();
                                default -> super.clearAt();
                            };
                        }

                        @Override
                        Timestamp served() {
                            return fault == Fault.LEASE_IGNORED ? Timestamp.ZERO : super.served();
                        }
                    });
            n.checked = n.shard.store.appliedIndex();
            n.promised = n.shard.watermark();
        }

        /** The shard, whose sequencer takes one more step before it hears that it leads no more. */
        private static Replica.Host late(Node n, Replica.Host host) {
            return new Replica.Host() {
                @Override
                public void lead(Lead lead, Timestamp served) throws IOException {
                    host.lead(lead, served);
                }

                @Override
                public void follow(String why) {
                    try {
                        n.shard.leader().sequencer.step();
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    host.follow(why);
                }

                @Override
                public void applied(List<LogRecord> records) {
                    host.applied(records);
                }

                @Override
                public void committed() {
                    host.committed();
                }

                @Override
                public Timestamp newest() {
                    return host.newest();
                }
            };
        }

        // ---- running ----

        void run() throws IOException {
            for (int end = 12_000; time < end; ) {
                step();
            }
            faulty = false;
            net.heal();
            net.faults(0, 0, 0, 5, 5);
            long until = time + 60_000;
            int before = acknowledged;
            while (acknowledged < before + 20) {
                step();
                late(until);
            }
            works = Long.MAX_VALUE;                         // no more; what is open is finished
            while (!open.isEmpty() || !settled()) {
                step();
                late(until);
            }
            finish();
        }

        private void late(long until) {
            if (time > until) {
                throw new Violation("not at work again 60 s after the faults ended: " + truth.size() + " committed, "
                        + open.size() + " open, " + nodes.values());
            }
        }

        boolean settled() {
            return nodes.values().stream().allMatch(n -> n.shard != null && n.checked == truth.size());
        }

        void step() throws IOException {
            time++;
            if (faulty) {
                mischief();
            }
            for (PeerMessage m : net.arrived(time)) {
                Node n = nodes.get(m.to());
                if (n.shard != null) {
                    n.inbox.add(m);
                }
            }
            for (Node n : nodes.values()) {
                if (n.shard == null) {
                    if (time >= n.downUntil || !faulty) {
                        guarded(n, () -> open(n));
                    }
                } else if (time >= n.pausedUntil || !faulty) {
                    guarded(n, () -> go(n));
                }
            }
        }

        interface Action {
            void run() throws IOException;
        }

        /** Does it; a disk that lost power in the midst of it takes the replica down. */
        private void guarded(Node n, Action a) {
            try {
                a.run();
            } catch (IOException | RuntimeException e) {
                if (e instanceof Violation || !n.io.crashed()) {
                    throw e instanceof Violation v ? v : new Violation("replica " + n + " at " + time + ": " + e, e);
                }
                crash(n);
            }
        }

        private void go(Node n) throws IOException {
            if ((time >= n.stuckUntil || !faulty) && (!n.inbox.isEmpty() || time >= n.shard.replicateAt())) {
                List<PeerMessage> heard = List.copyOf(n.inbox);
                n.inbox.clear();
                boolean goesOn = n.shard.replicate(heard);
                for (ReplicaEvent e : n.shard.replicaEvents()) {
                    if (e instanceof ReplicaEvent.Leads l && Math.min(Math.min(l.noticing(), l.electing()),
                            Math.min(l.applying(), Math.min(l.lease(), l.opening()))) < 0) {
                        throw new AssertionError("a takeover in less than no time: " + l);
                    }
                }
                if (!goesOn) {
                    tally.copies++;
                    long had = n.shard.store.appliedIndex();
                    lost(n);
                    n.shard.close();
                    n.shard = null;
                    open(n);
                    if (n.checked <= had) {
                        throw new Violation("replica " + n + " had applied " + had + " before a copy took its place");
                    }
                    return;
                }
            }
            if (r.nextInt(50) == 0) {
                n.woken.add(Step.COMPACTOR);
            }
            for (String name : List.copyOf(n.woken)) {
                if (r.nextInt(3) == 0) {
                    n.woken.remove(name);
                    for (Step s : n.shard.steps()) {
                        if (s.name().equals(name) && s.step()) {
                            n.woken.add(name);
                        }
                    }
                }
            }
            check(n);
            clients(n);
        }

        /** What it applied is what the others did; one leads a term. */
        private void check(Node n) throws IOException {
            long to = n.shard.store.appliedIndex();
            while (n.checked < to) {
                List<LogRecord> found = n.shard.store.readLog(n.checked + 1, to, Integer.MAX_VALUE);
                if (found.isEmpty()) {
                    throw new Violation("replica " + n + " has no record " + (n.checked + 1) + ", which it applied");
                }
                for (LogRecord x : found) {
                    n.checked++;
                    if (x.index() != n.checked) {
                        throw new Violation("replica " + n + " has record " + x.index() + " at " + n.checked);
                    }
                    if (x.type() == LogFormat.COMMIT && x.commit().txnId() != FeedLog.OWN
                            && !x.commit().commitTs().isAfter(n.promised)) {
                        throw new Violation("replica " + n + " applied a commit at " + x.commit().commitTs()
                                + ", record " + x.index() + ", once its watermark was " + n.promised);
                    }
                    if (truth.size() < x.index()) {
                        truth.add(x);
                        continue;
                    }
                    LogRecord is = truth.get((int) x.index() - 1);
                    if (is.term() != x.term() || is.type() != x.type() || !Arrays.equals(is.payload(), x.payload())) {
                        throw new Violation("replica " + n + " applied another record at " + x.index() + ", of term "
                                + x.term() + " and not " + is.term());
                    }
                }
            }
            n.promised = n.shard.watermark();
            boolean leads = n.shard.leads();
            if (leads && !n.led) {
                tally.leads++;
                Integer before = leaders.putIfAbsent(n.shard.replica.term(), n.id);
                long term = n.shard.replica.term();
                if (before != null && before == n.id && n.handedIn == term) {
                    tally.resumed++;            // the one it handed over to did not take the lead
                } else if (before != null) {
                    throw new Violation("replicas " + before + " and " + n.id + " led term " + n.shard.replica.term());
                }
            }
            n.led = leads;
        }

        // ---- what goes wrong ----

        private void mischief() {
            if (r.nextInt(900) == 0) {
                net.heal();
                int kind = r.nextInt(4);
                if (kind == 0) {
                    Set<Integer> side = new HashSet<>();
                    members.stream().filter(m -> r.nextBoolean()).forEach(side::add);
                    net.part(members, side);
                } else if (kind == 1) {
                    for (Node n : nodes.values()) {              // a leader cut off, which does not know it yet
                        if (n.shard != null && n.shard.leads()) {
                            net.part(members, Set.of(n.id));
                        }
                    }
                } else if (kind == 2) {
                    for (Node n : nodes.values()) {              // one that cannot find out, and serves until its lease ends
                        if (n.shard != null && n.shard.leads()) {
                            n.stuckUntil = time + 4_000;
                            n.readUntil = n.stuckUntil;
                        }
                    }
                }
            }
            Node n = nodes.get(1 + r.nextInt(members.size()));
            switch (r.nextInt(2_500)) {
                case 0 -> crash(n);
                case 1, 2 -> n.io.crashAfter(1 + r.nextInt(8));      // in the midst of what it writes next
                case 3, 4 -> n.pausedUntil = time + r.nextInt(2_000);
                case 5, 6, 7 -> n.stuckUntil = time + r.nextInt(2_000);
                case 8, 9 -> nodes.values().stream().filter(l -> l.shard != null && l.shard.leads()
                        && l.pausedUntil <= time).findFirst().ifPresent(this::handOver);
                default -> { }
            }
        }

        /** An administrator has the leader hand over, to one that may be gone before it has all there is. */
        private void handOver(Node n) {
            guarded(n, () -> {
                int to;
                try {
                    to = n.shard.replica.mayTake(0);
                    n.shard.replica.handOver(to, "an administrator");
                } catch (dev.vexelray.knowledge.api.EngineException e) {
                    return;                 // none can take it, or its lead is over already
                }
                n.handedIn = n.shard.replica.term();
                tally.handed++;
                if (r.nextInt(3) == 0) {
                    net.part(members, Set.of(to));          // it is never told, or never heard: this one leads again
                }
            });
        }

        private void crash(Node n) {
            if (n.shard == null && !n.io.crashed()) {
                return;
            }
            tally.crashes++;
            lost(n);
            n.shard = null;
            n.downUntil = time + 1 + r.nextInt(r.nextBoolean() ? 50 : 4_000);
            n.io.restart(new FaultyFileIO.Survival() {
                @Override
                public int keptDirectoryChanges(int pending) {
                    return r.nextInt(pending + 1);
                }

                @Override
                public int keptUnforcedBytes(String name, int unforced) {
                    return r.nextInt(unforced + 1);
                }

                @Override
                public boolean damaged(String name) {
                    return r.nextInt(4) == 0;
                }
            });
        }

        /** Whoever was at a replica that is gone knows nothing of what became of it. */
        private void lost(Node n) {
            for (Work w : open) {
                if (w.at == n) {
                    tally.doubted += w.answer != null && !w.doubted ? 1 : 0;
                    w.doubted |= w.answer != null;
                    w.drop();
                }
            }
        }

        // ---- the clients ----

        private void clients(Node n) {
            for (Work w : List.copyOf(open)) {
                if (w.at == n && w.answer != null && w.answer.isDone()) {
                    answered(n, w);
                }
            }
            if (!n.shard.leads()) {
                for (Work w : open) {
                    if (w.at == n && w.answer == null) {
                        w.drop();                           // it would be refused; it begins again elsewhere
                    }
                }
                return;
            }
            Timestamp now = n.shard.hlc.now();
            if (r.nextInt(4) == 0 && n.shard.leader().sequencer.canRead(now)) {
                Timestamp newest = newestAnswer;
                try (Txn t = n.shard.begin(TxnOptions.snapshot())) {
                    fresh(n, t, newest);
                }
            }
            if (time < n.readUntil && faulty) {
                return;
            }
            if (open.stream().filter(w -> w.at == null || w.at == n).count() < 6 && works < Long.MAX_VALUE
                    && r.nextInt(8) == 0) {
                Set<Integer> some = new TreeSet<>();
                for (int k = 1 + r.nextInt(3); k > 0; k--) {
                    some.add(r.nextInt(COUNTERS));
                }
                open.add(new Work(++works, List.copyOf(some)));
            }
            for (Work w : List.copyOf(open)) {
                if (w.at == null && r.nextInt(4) == 0 || w.at == n && w.answer == null && time >= w.commitAt) {
                    act(n, w);
                }
            }
        }

        /** A read that begins after a commit was acknowledged sees it, wherever it is served. */
        private static void fresh(Node n, Txn t, Timestamp newest) {
            if (!t.snapshot().isAfter(newest)) {
                throw new Violation("replica " + n + " reads at " + t.snapshot() + ", after a commit at " + newest
                        + " was acknowledged");
            }
        }

        private void act(Node n, Work w) {
            Sequencer q = n.shard.leader().sequencer;
            try {
                if (w.at == null) {
                    if (!q.canRead(n.shard.hlc.now())) {
                        return;
                    }
                    Timestamp newest = newestAnswer;
                    w.txn = n.shard.begin(TxnOptions.snapshot());
                    fresh(n, w.txn, newest);
                    w.at = n;
                    w.commitAt = time + (r.nextBoolean() ? 0 : r.nextInt(400));
                    return;
                }
                if (!q.canRead(w.txn.snapshot())) {
                    return;
                }
                for (int c = 0; c < COUNTERS; c++) {
                    boolean raise = w.counters.contains(c);
                    if (!raise && r.nextInt(3) != 0) {
                        continue;
                    }
                    Id id = start.counters().get(c);
                    long value = (Long) w.txn.get("counter", id).orElseThrow().get(0);
                    reads.add(new Read(c, w.txn.snapshot(), value, n.id));
                    if (raise) {
                        w.txn.update("counter", id, Row.of(value + 1));
                    }
                }
                w.txn.insert("mark", Row.of(w.id));
                w.answer = w.txn.commitAsync(CommitOptions.idempotencyKey(w.key));
            } catch (NotLeader e) {
                w.drop();
            } catch (EngineException e) {
                String why = String.valueOf(e.getMessage());
                if (!why.contains("reservation") && !why.contains("cannot read at")) {
                    throw e;
                }
                if (w.txn != null) {
                    w.txn.close();
                }
                w.drop();
            }
        }

        private void answered(Node n, Work w) {
            Outcome o;
            try {
                o = w.answer.join();
            } catch (CompletionException e) {
                if (!(e.getCause() instanceof NotLeader l)) {
                    throw e;
                }
                tally.doubted += l.inDoubt() && !w.doubted ? 1 : 0;
                if (!l.inDoubt() && !w.doubted && r.nextBoolean()) {
                    open.remove(w);
                    refused.add(w.id);
                    tally.refused++;
                    return;
                }
                w.doubted |= l.inDoubt();
                w.drop();
                return;
            }
            Timestamp at = o instanceof Outcome.Committed c ? c.commitTs()
                    : o instanceof Outcome.Duplicate d && d.original() instanceof Outcome.Committed c ? c.commitTs()
                    : null;
            open.remove(w);
            if (at == null) {
                tally.conflicts++;                          // and it is given up: its key says so for good
                return;
            }
            tally.found += o instanceof Outcome.Duplicate ? 1 : 0;
            tally.acknowledged++;
            acknowledged++;
            answered.put(w.id, at);
            newestAnswer = Timestamp.max(newestAnswer, at);
        }

        // ---- at the end ----

        private void finish() throws IOException {
            Timestamp last = Timestamp.ZERO;
            Map<Long, Timestamp> marked = new HashMap<>();
            List<TreeMap<Timestamp, Long>> counters = new ArrayList<>();
            for (int i = 0; i < COUNTERS; i++) {
                counters.add(new TreeMap<>());
            }
            Map<List<Object>, byte[]> versions = new HashMap<>();
            for (LogRecord x : truth) {
                if (x.type() != LogFormat.COMMIT) {
                    continue;
                }
                CommitRecord c = x.commit();
                if (c.txnId() != FeedLog.OWN) {
                    if (!c.commitTs().isAfter(last)) {
                        throw new Violation("record " + x.index() + " commits at " + c.commitTs() + ", after " + last);
                    }
                    last = c.commitTs();
                }
                for (CommitRecord.Write w : c.writes()) {
                    if (w.objectId() == start.markTable()) {
                        long work = (Long) RowCodec.decode(MARK.types(), w.value()).get(0);
                        if (marked.put(work, c.commitTs()) != null) {
                            throw new Violation("work " + work + " was committed twice");
                        }
                    } else if (w.objectId() == start.counterTable()) {
                        int i = start.counters().indexOf((Id) Keys.decode(w.key()).getLast());
                        long value = (Long) RowCodec.decode(COUNTER.types(), w.value()).get(0);
                        TreeMap<Timestamp, Long> of = counters.get(i);
                        if (value != (of.isEmpty() ? 0 : of.lastEntry().getValue() + 1)) {
                            throw new Violation("counter " + i + " goes to " + value + " at " + c.commitTs() + ", from "
                                    + of.lastEntry());
                        }
                        of.put(c.commitTs(), value);
                    } else {
                        continue;
                    }
                    versions.put(List.of(w.objectId(), ByteBuffer.wrap(w.key()), c.commitTs()), w.value());
                }
            }
            for (Map.Entry<Long, Timestamp> a : answered.entrySet()) {
                if (!a.getValue().equals(marked.get(a.getKey()))) {
                    throw new Violation("work " + a.getKey() + " was acknowledged at " + a.getValue() + " and is in the log at "
                            + marked.get(a.getKey()));
                }
            }
            for (Read x : reads) {
                Map.Entry<Timestamp, Long> is = counters.get(x.counter()).floorEntry(x.at());
                if (is == null || is.getValue() != x.value()) {
                    throw new Violation(x + ", where the log says " + is);
                }
            }
            for (long id : refused) {
                if (marked.containsKey(id)) {
                    throw new Violation("work " + id + " was refused without doubt and is in the log at " + marked.get(id));
                }
            }
            tally.reads += reads.size();
            for (Node n : nodes.values()) {
                for (Map.Entry<List<Object>, byte[]> v : versions.entrySet()) {
                    byte[] key = ((ByteBuffer) v.getKey().get(1)).array();
                    byte[] has = n.shard.store.get((Integer) v.getKey().get(0), key, (Timestamp) v.getKey().get(2));
                    if (!Arrays.equals(v.getValue(), has)) {
                        throw new Violation("replica " + n + " lacks a version at " + v.getKey().get(2));
                    }
                }
                n.shard.close();
            }
        }
    }

    /** Runs one seed; what went wrong, or {@code null}. */
    static Throwable run(long seed, Fault fault, Tally tally, Start start) {
        try {
            new Cluster(seed, fault, tally, start).run();
            return null;
        } catch (RuntimeException | IOException e) {
            return e;
        }
    }

    @Test
    void whateverFailsNothingAcknowledgedIsLost() throws IOException {
        Tally tally = new Tally();
        Start start = Start.make();
        Long one = Long.getLong("knowledge.cluster.seed");
        long seeds = one != null ? one + 1 : Long.getLong("knowledge.cluster.seeds", 150);
        for (long seed = one != null ? one : 0; seed < seeds; seed++) {
            Throwable e = run(seed, Fault.NONE, tally, start);
            if (e != null) {
                throw new AssertionError("seed " + seed + " (-Dknowledge.cluster.seed=" + seed + "): " + e.getMessage(),
                        e);
            }
        }
        System.out.println("ClusterTest: " + (one != null ? 1 : seeds) + " clusters: " + tally);
        if (one == null && seeds >= 100) {
            assertTrue(tally.acknowledged > 50 * seeds && tally.leads > 3 * seeds && tally.crashes > 3 * seeds
                    && tally.copies > seeds / 4 && tally.found > seeds / 20 && tally.conflicts > seeds
                    && tally.doubted > seeds / 2 && tally.handed > seeds / 2 && tally.resumed > seeds / 40, tally.toString());
        }
    }

    @Test
    void everyPlantedFaultIsSeen() throws IOException {
        Start start = Start.make();
        for (Fault fault : Fault.values()) {
            if (fault == Fault.NONE) {
                continue;
            }
            Throwable seen = null;
            long seed = 0;
            while (seen == null && seed < 1_500) {
                seen = run(seed++, fault, new Tally(), start);
            }
            System.out.println("ClusterTest: " + fault + " seen at seed " + (seed - 1) + ": " + seen);
            assertTrue(seen != null, fault + " was not seen in " + seed + " clusters");
        }
    }
}
