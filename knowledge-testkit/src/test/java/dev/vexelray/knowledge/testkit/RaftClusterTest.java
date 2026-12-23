package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.raft.Ballot;
import dev.vexelray.knowledge.raft.Entry;
import dev.vexelray.knowledge.raft.Input;
import dev.vexelray.knowledge.raft.Log;
import dev.vexelray.knowledge.raft.Message;
import dev.vexelray.knowledge.raft.Output;
import dev.vexelray.knowledge.raft.Raft;
import dev.vexelray.knowledge.raft.Role;
import dev.vexelray.knowledge.raft.Settings;
import dev.vexelray.knowledge.raft.Terms;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.log.LogRecovery;
import dev.vexelray.knowledge.storage.log.LogWriter;
import dev.vexelray.knowledge.storage.store.Vote;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.9, on the replication core alone: clusters of one, three and five replicas, each with its real log and
 * vote files on a disk that can lose power at any write, a clock of its own, and links that lose, delay, repeat, reorder
 * and part. Everything runs on one thread from one seed, so a seed that fails fails again.
 *
 * <p>After every step: at most one leader a term, one vote a term, logs that match, a new leader that has everything
 * committed, nothing committed that is not on a majority of disks, and the same records applied everywhere. At the end
 * the faults stop, and the cluster must work again. {@link Fault} are mistakes a host could make, or Raft without one of
 * its rules; each must be seen.
 *
 * <p>{@code -Dknowledge.raft.seeds} sets how many seeds; {@code -Dknowledge.raft.seed} runs one, and
 * {@code -Dknowledge.raft.trace=true} prints its every step.
 */
final class RaftClusterTest {

    /** What is wrong with a cluster. */
    enum Fault {
        NONE,
        /** A vote is sent before it is on disk. */
        VOTE_BEFORE_FORCE,
        /** Records are called forced as soon as they are written. */
        FORCED_TOO_EARLY,
        /** A replica that lost its disk joins in again as if new. */
        WIPED,
        /** Any log is good enough to be voted for. */
        ANY_LOG_WINS
    }

    static final class Violation extends RuntimeException {
        Violation(String what) {
            super(what);
        }
    }

    /** The applied state on a disk: what each record up to {@code index} said. Taken as written whole. */
    record State(long index, long term, List<Long> applied) {
        static final State EMPTY = new State(0, 0, List.of());
    }

    /** What goes over a link: a message, or the applied state for a replica that is far behind. */
    record Parcel(int from, int to, Message message, State copy) {
    }

    /** What happened in all runs, to show that they were not idle. */
    static final class Tally {
        long commits;
        long elections;
        long crashes;
        long replaced;
        long copies;
        long handedOver;
        long lost;
        /**
         * From the end of the faults to a leader that a majority follows, in simulated milliseconds, for clusters with the
         * default election times.
         */
        final List<Long> waits = new ArrayList<>();

        long within(double share) {
            List<Long> sorted = waits.stream().sorted().toList();
            return sorted.isEmpty() ? 0 : sorted.get((int) (share * (sorted.size() - 1)));
        }

        @Override
        public String toString() {
            return commits + " commits, " + elections + " leaders, " + crashes + " crashes, " + replaced
                    + " writes replaced records, " + copies + " copies, " + handedOver + " handed over, " + lost
                    + " messages lost; a leader followed after the faults end in " + within(0.5) + " ms (median), "
                    + within(0.99) + " (99 %), " + within(1) + " (longest)";
        }
    }

    static final class Cluster {

        static final boolean TRACE = Boolean.getBoolean("knowledge.raft.trace");
        final Random r;
        final Fault fault;
        final Tally tally;
        final SimulatedNetwork<Parcel> net;
        final List<Integer> members = new ArrayList<>();
        final Map<Integer, Replica> replicas = new TreeMap<>();
        final Settings settings;
        final LogConfig logs;
        final int forceMillis;
        long time;
        long lastId;
        boolean faulty = true;

        // What must hold.
        final Map<Long, Integer> leaders = new HashMap<>();
        final Map<List<Long>, Integer> votes = new HashMap<>();
        /** Each record by index and term: what it says, and the term before it. */
        final Map<List<Long>, List<Long>> records = new HashMap<>();
        /** What each committed record says, from index 1. */
        final List<Long> truth = new ArrayList<>();
        /** The term of the replica that first called each committed. */
        final List<Long> committedIn = new ArrayList<>();

        Cluster(long seed, Fault fault, Tally tally) throws IOException {

            r = new Random(seed * 0x9E3779B97F4A7C15L);
            this.fault = fault;
            this.tally = tally;
            net = new SimulatedNetwork<>(r);
            int n = r.nextInt(12) == 0 && fault == Fault.NONE ? 1 : r.nextBoolean() ? 3 : 5;
            settings = r.nextBoolean() ? new Settings(100, 1_000, 2_000, 1 + r.nextInt(200), 1 + r.nextInt(8))
                    : new Settings(30, 100, 200, 1 + r.nextInt(200), 1 + r.nextInt(8));      // where elections collide
            logs = new LogConfig(200 + r.nextInt(2_000), 4_096);
            forceMillis = 1 + r.nextInt(20);
            net.faults(r.nextInt(4) == 0 ? 0 : r.nextDouble() * 0.2, r.nextDouble() * 0.1, r.nextDouble() * 0.1,
                    1 + r.nextInt(30), 1 + r.nextInt(3_000));
            for (int i = 1; i <= n; i++) {
                members.add(i);
            }
            for (int i : members) {
                replicas.put(i, new Replica(i));
            }
        }

        void run() throws IOException {
            for (int end = 15_000; time < end; ) {
                step();
            }
            faulty = false;
            net.heal();
            net.faults(0, 0, 0, 5, 5);
            long healed = time;
            // The slowest election is a few tries of the longest time; far longer is stuck.
            long until = time + 60_000;
            int working = truth.size();
            boolean waiting = settings.electionMaxMillis() == Settings.DEFAULT.electionMaxMillis();
            while (!settled() || truth.size() < working + 20) {
                step();
                if (waiting && led()) {
                    waiting = false;
                    tally.waits.add(time - healed);
                }
                if (time > until) {
                    throw new Violation("not at work again 60 s after the faults ended: " + truth.size()
                            + " committed, " + replicas.values());
                }
            }

            tally.commits += truth.size();
            tally.lost += net.lost();
            if (new HashSet<>(truth).size() != truth.size()) {
                throw new Violation("a record was committed twice");
            }
        }

        /** Whether a majority follows one leader. */
        boolean led() {
            return replicas.values().stream().anyMatch(l -> l.raft != null && l.raft.accepts()
                    && 2 * replicas.values().stream().filter(x -> x.raft != null && x.raft.leader() == l.id
                    && x.raft.term() == l.raft.term()).count() > members.size());
        }

        /** Whether every replica runs, knows a leader and has applied nearly all that is committed. */
        boolean settled() {
            return replicas.values().stream().allMatch(x -> x.raft != null && x.applied.size() >= truth.size() - 10
                    && x.raft.leader() != 0);
        }

        void step() throws IOException {
            time++;
            if (faulty) {
                mischief();
            }
            for (Parcel p : net.arrived(time)) {
                replicas.get(p.to()).hear(p);
            }
            for (Replica x : replicas.values()) {
                x.go();
            }
        }

        void mischief() {
            if (r.nextInt(700) == 0) {
                net.heal();
                int kind = r.nextInt(4);
                if (kind == 0) {
                    Set<Integer> side = new HashSet<>();
                    members.stream().filter(m -> r.nextBoolean()).forEach(side::add);
                    net.part(members, side);
                } else if (kind == 1) {
                    for (int i = 0; i < members.size(); i++) {           // some directions only
                        net.cut(members.get(r.nextInt(members.size())), members.get(r.nextInt(members.size())));
                    }
                }
            }
            Replica x = replicas.get(1 + r.nextInt(members.size()));
            switch (r.nextInt(3_000)) {
                case 0, 1 -> x.crash();
                case 2, 3 -> x.io.crashAfter(1 + r.nextInt(6));          // in the midst of what it writes next
                case 4, 5 -> x.pausedUntil = time + r.nextInt(3_000);
                default -> { }
            }
        }

        /** One replica: the core, and a host that does what it asks. */
        final class Replica implements Log {
            final int id;
            FaultyFileIO io = new FaultyFileIO();
            State state = State.EMPTY;
            /** What is certainly on its disk, by index, beyond {@link #state}. Outlives a crash. */
            final TreeMap<Long, Long> disk = new TreeMap<>();
            final double rate = 0.8 + r.nextDouble() * 0.4;
            final long offset = r.nextInt(1_000_000);

            Raft raft;
            LogWriter writer;
            final TreeMap<Long, Entry> log = new TreeMap<>();
            List<Long> applied = new ArrayList<>();
            long written;
            long forceAt;
            long forcedWrite;
            long tellAt;
            Vote lateVote;
            long pausedUntil;
            long downUntil;
            final List<Parcel> inbox = new ArrayList<>();

            Replica(int id) throws IOException {
                this.id = id;
                start();
            }

            long clock() {
                return offset + (long) (time * rate);
            }

            void start() throws IOException {
                LogRecovery.Recovered rec = LogRecovery.recover(io, logs);
                Terms terms = new Terms(state.index(), state.term());
                log.clear();
                if (rec.nextIndex() <= state.index()) {
                    // It stopped with a copied state and no log after it.
                    for (String name : io.list()) {
                        if (LogFormat.segmentNumber(name) > 0) {
                            io.delete(name);
                        }
                    }
                    rec = empty(state.index() + 1);
                }
                for (LogRecord x : rec.records()) {
                    log.put(x.index(), new Entry(x.index(), x.term(), x.type(), x.payload()));
                    if (x.index() > state.index()) {
                        terms.add(x.term());
                    }
                }
                disk.forEach((i, says) -> {
                    if (i > state.index() && (!log.containsKey(i) || says(log.get(i)) != says)) {
                        throw new Violation("replica " + id + " lost record " + i + ", which was forced");
                    }
                });
                disk.clear();
                log.forEach((i, e) -> disk.put(i, says(e)));
                writer = LogWriter.open(io, logs, rec);
                Vote v = Vote.read(io);
                applied = new ArrayList<>(state.applied());
                written = 0;
                forceAt = 0;
                tellAt = 0;
                raft = new Raft(id, members, settings, new Ballot(v.term(), v.to()), terms, state.index(), this,
                        r.nextLong(), clock());
            }

            private LogRecovery.Recovered empty(long next) {
                return new LogRecovery.Recovered(List.of(), 0,
                        new LogRecovery.Tail(LogRecovery.TailState.NONE, 0, 0, 0, 0), List.of(), next);
            }

            void crash() {
                if (raft == null && !io.crashed()) {
                    return;                                   // it is down already
                }
                tally.crashes++;
                raft = null;
                lateVote = null;
                inbox.clear();
                downUntil = time + 1 + r.nextInt(r.nextBoolean() ? 50 : 4_000);
                boolean nothing = r.nextBoolean();
                io.restart(nothing ? FaultyFileIO.Survival.NOTHING_UNFORCED : new FaultyFileIO.Survival() {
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
                if (fault == Fault.WIPED && r.nextBoolean()) {
                    io = new FaultyFileIO();
                    state = State.EMPTY;
                    disk.clear();
                }
            }

            void hear(Parcel p) {
                if (raft != null) {
                    inbox.add(p);
                }
            }

            /** All it has to do at this time. */
            void go() throws IOException {
                if (raft == null) {
                    if (time >= downUntil || !faulty) {
                        try {
                            start();
                        } catch (FaultyFileIO.CrashedException e) {
                            crash();                          // while it recovers
                        }
                    }
                    return;
                }
                if (time < pausedUntil && faulty) {
                    return;
                }
                try {
                    List<Parcel> in = List.copyOf(inbox);
                    inbox.clear();
                    for (Parcel p : in) {
                        if (p.message() != null) {
                            take(new Input.Heard(p.message()));
                        } else if (raft.wantsCopy(p.copy().index(), p.copy().term())) {
                            install(p.copy());
                        }
                    }
                    if (forceAt != 0 && time >= forceAt && tellAt == 0) {
                        forceAt = 0;
                        if (lateVote != null) {
                            lateVote.write(io);
                            lateVote = null;
                        }
                        writer.force();
                        forced();
                        forcedWrite = written;
                        tellAt = time + r.nextInt(20);        // the core hears of it later, perhaps after more writes
                    }
                    if (tellAt != 0 && time >= tellAt) {
                        tellAt = 0;
                        take(new Input.Forced(forcedWrite));
                    }
                    if (clock() >= raft.wakeAt()) {
                        take(new Input.Tick());
                    }
                    if (raft.accepts() && r.nextInt(20) == 0) {
                        propose(1 + r.nextInt(4));
                    }
                    if (raft.role() == Role.LEADER) {
                        lead();
                    }
                    if (applied.size() > state.index() + 30 && r.nextInt(200) == 0) {
                        long to = applied.size() - r.nextInt(20);
                        state = new State(to, raft.termAt(to), List.copyOf(applied.subList(0, (int) to)));
                        take(new Input.Dropped(to));
                        log.headMap(to, true).clear();
                    }
                } catch (FaultyFileIO.CrashedException e) {
                    crash();
                }
            }

            void lead() throws IOException {
                for (Raft.Follower f : raft.followers()) {
                    if (f.needsCopy() && r.nextInt(100) == 0) {
                        net.send(time, id, f.id(), new Parcel(id, f.id(), null, state));
                    }
                }
                if (faulty && members.size() > 1 && raft.accepts() && r.nextInt(4_000) == 0) {
                    tally.handedOver++;
                    take(new Input.HandOver(0));
                }
            }

            void propose(int n) throws IOException {
                List<Input.Item> items = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    items.add(new Input.Item(LogFormat.LEASE,
                            new LeaseRecord(Timestamp.ofMicros(++lastId), id).encode()));
                }
                take(new Input.Propose(items));
            }

            /** Puts a copy in place of the state and the log. In one go: how a store does it safely is W4's. */
            void install(State copy) throws IOException {
                io.crashAfter(Long.MAX_VALUE / 2);
                tally.copies++;
                writer.close();
                for (String name : io.list()) {
                    if (LogFormat.segmentNumber(name) > 0) {
                        io.delete(name);
                    }
                }
                io.syncDirectory();
                writer = LogWriter.open(io, logs, empty(copy.index() + 1));
                log.clear();
                disk.clear();
                state = copy;
                forceAt = 0;
                tellAt = 0;                                   // what was written is gone
                applied = new ArrayList<>(copy.applied());
                check(applied);
                take(new Input.Copied(copy.index(), copy.term()));
            }

            void take(Input in) throws IOException {
                Output o = raft.step(clock(), in);
                if (TRACE) {
                    System.out.println(time + " " + id + " " + in + " -> " + o.change() + " " + o.messages());
                }
                if (o.ballot() != null) {
                    Vote v = new Vote(o.ballot().term(), o.ballot().to());
                    if (fault == Fault.VOTE_BEFORE_FORCE) {
                        lateVote = v;
                        forceAt = forceAt == 0 ? time + 200 : forceAt;
                    } else {
                        v.write(io);
                    }
                }
                if (o.change() != null) {
                    changed(o.change());
                }
                for (Message m : o.messages()) {
                    send(m);
                }
                if (o.write() != null) {
                    write(o.write());
                    if (fault == Fault.FORCED_TOO_EARLY) {
                        take(new Input.Forced(written));
                    }
                }
                apply(o.committed());
                if (o.change() != null && o.change().role() == Role.LEADER && raft.accepts()) {
                    propose(1);                               // as a new leader must
                }
            }

            private void send(Message m) {
                if (m instanceof Message.Voted v && v.granted() && !v.trial()) {
                    Integer before = votes.putIfAbsent(List.of((long) id, v.term()), v.to());
                    if (before != null && before != v.to()) {
                        throw new Violation("replica " + id + " voted for " + before + " and " + v.to() + " in term "
                                + v.term());
                    }
                }
                if (fault == Fault.ANY_LOG_WINS && m instanceof Message.AskVote a) {
                    m = new Message.AskVote(a.from(), a.to(), a.term(), a.trial(), Long.MAX_VALUE, Long.MAX_VALUE);
                }

                net.send(time, id, m.to(), new Parcel(id, m.to(), m, null));
            }

            private void write(Output.Write w) throws IOException {
                written = w.number();
                if (w.from() < writer.nextIndex()) {
                    tally.replaced++;
                    disk.tailMap(w.from(), true).clear();     // gone from here on, whether or not a crash comes between
                    writer.replaceFrom(w.from(), w.entries().getFirst().term());
                    log.tailMap(w.from(), true).clear();
                    log.forEach((i, e) -> disk.put(i, says(e)));       // the seal forced them
                }
                for (Entry e : w.entries()) {
                    if (e.index() != writer.nextIndex()) {
                        throw new Violation("record " + e + " written at " + writer.nextIndex());
                    }
                    long before = e.index() == 1 ? 0 : log.containsKey(e.index() - 1) ? log.get(e.index() - 1).term()
                            : state.term();
                    List<Long> is = List.of(says(e), before);
                    List<Long> was = records.putIfAbsent(List.of(e.index(), e.term()), is);
                    if (was != null && !was.equals(is)) {
                        throw new Violation("two records " + e + ": " + was + " and " + is);
                    }
                    writer.term(e.term());
                    writer.append(e.type(), e.payload());
                    log.put(e.index(), e);
                }
                forceAt = forceAt != 0 ? forceAt
                        : time + 1 + r.nextInt(faulty && r.nextInt(50) == 0 ? 1_500 : forceMillis);
            }

            private void forced() {
                log.forEach((i, e) -> disk.put(i, says(e)));
            }

            private void apply(long committed) {
                while (applied.size() < committed) {
                    long i = applied.size() + 1;
                    long says = says(log.get(i));
                    if (truth.size() < i) {
                        truth.add(says);
                        committedIn.add(raft.term());
                        long has = replicas.values().stream().filter(x -> x.state.index() >= i
                                || x.disk.getOrDefault(i, 0L) == says).count();
                        if (2 * has <= members.size() && replicas.size() == members.size()) {
                            throw new Violation("record " + i + " is called committed, on " + has + " of "
                                    + members.size() + " disks");
                        }
                    } else if (truth.get((int) i - 1) != says) {
                        throw new Violation("replica " + id + " applied " + says + " at " + i + ", where "
                                + truth.get((int) i - 1) + " was committed");
                    }
                    applied.add(says);
                }
            }

            private void check(List<Long> state) {
                if (!truth.subList(0, state.size()).equals(state)) {
                    throw new Violation("replica " + id + " took a copy of what was not committed");
                }
            }

            private void changed(Output.Change c) {
                if (c.role() != Role.LEADER) {
                    return;
                }
                Integer before = leaders.putIfAbsent(c.term(), id);
                if (before != null) {
                    throw new Violation("replicas " + before + " and " + id + " both lead term " + c.term());
                }
                tally.elections++;
                for (long i = state.index() + 1; i <= truth.size(); i++) {
                    // One that wins an earlier term late, when a later leader has committed, may lack it: it can commit
                    // nothing any more.
                    if (committedIn.get((int) i - 1) < c.term() && (!log.containsKey(i) || says(log.get(i)) != truth.get((int) i - 1))) {
                        throw new Violation("replica " + id + " leads term " + c.term() + " without record " + i
                                + ", which was committed");
                    }
                }
            }

            private static long says(Entry e) {
                return LeaseRecord.decode(e.payload()).until().wallMicros();
            }

            @Override
            public List<Entry> read(long from, long to, int bytes) {
                if (from <= state.index()) {
                    throw new Violation("record " + from + " is asked for, which was dropped");
                }
                if (r.nextInt(20) == 0) {
                    return List.of();                         // not to be had at the moment
                }
                List<Entry> out = new ArrayList<>();
                int size = 0;
                for (long i = from; i <= to && (out.isEmpty() || size < bytes); i++) {
                    out.add(log.get(i));
                    size += log.get(i).payload().length;
                }
                return out;
            }

            @Override
            public String toString() {
                return raft == null ? id + " is down" : id + " " + raft.role() + " in term " + raft.term() + " of "
                        + raft.leader() + ", applied " + applied.size() + " of " + raft.last();
            }
        }
    }

    /** Runs one seed; what went wrong, or {@code null}. */
    static Throwable run(long seed, Fault fault, Tally tally) {
        try {
            new Cluster(seed, fault, tally).run();
            return null;
        } catch (Violation | IllegalStateException | IllegalArgumentException | IOException e) {
            return e;
        }
    }

    @Test
    void whateverFailsNothingCommittedIsLostOrChanged() {
        Tally tally = new Tally();
        Long one = Long.getLong("knowledge.raft.seed");
        long seeds = one != null ? one + 1 : Long.getLong("knowledge.raft.seeds", 2_000);
        for (long seed = one != null ? one : 0; seed < seeds; seed++) {
            Throwable e = run(seed, Fault.NONE, tally);
            if (e != null) {
                throw new AssertionError("seed " + seed + " (-Dknowledge.raft.seed=" + seed + "): " + e.getMessage(), e);
            }
        }
        System.out.println("RaftClusterTest: " + (one != null ? 1 : seeds) + " clusters: " + tally);
        if (one == null && seeds >= 400) {
            assertTrue(tally.commits > 100 * seeds && tally.elections > 5 * seeds && tally.crashes > 2 * seeds
                    && tally.replaced > seeds / 4 && tally.copies > seeds / 10 && tally.handedOver > seeds / 10,
                    tally.toString());
            assertTrue(tally.within(0.99) < 6_000, "elections take too long: " + tally);
        }
    }

    @Test
    void everyPlantedFaultIsSeen() {
        for (Fault fault : Fault.values()) {
            if (fault == Fault.NONE) {
                continue;
            }
            Tally tally = new Tally();
            Throwable seen = null;
            long seed = 0;
            while (seen == null && seed < 400) {
                seen = run(seed++, fault, tally);
            }
            System.out.println("RaftClusterTest: " + fault + " seen at seed " + (seed - 1) + ": " + seen);
            assertTrue(seen != null, fault + " was not seen in " + seed + " clusters");
        }
    }
}
