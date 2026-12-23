package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.NotLeader;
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
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.storage.store.Vote;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * One replica of the shard: its store's log, and the replication core that says who leads and what is committed (slice 7
 * plan §6.2, §6.4, §6.5). It does what the core's {@link Output} asks, in its order.
 *
 * <p><b>Following,</b> it writes the leader's records to the log, answers once they are on disk, and applies them once
 * they are committed.
 *
 * <p><b>Taking over.</b> Once elected it puts a record of its own in the log, which grants nothing. When that is
 * committed and applied, so is everything it inherited. It then waits until its clock is {@code max_offset} past every
 * lease in the log, and only then does the shard get a {@link Leader} ({@code proofs/KnowledgeProofs/Failover.lean}).
 * Until then it refuses reads and commits alike.
 *
 * <p><b>Leading,</b> the sequencer writes the log, through a {@link Lead} that ends with the term.
 *
 * <p><b>A copy.</b> A follower that lacks what the leader no longer keeps asks for the leader's segments, a piece at a
 * time, beside its own. When all are there they take the place of its store, and {@link #copied} says that the shard
 * is to be closed and opened again.
 *
 * <p><b>One replica alone</b> is a majority of one. It elects itself, has inherited nothing it does not know to be
 * committed, and hears from nobody.
 *
 * <p>One thread calls {@link #step}. The sequencer's appends, and either may ask what is committed.
 */
class Replica implements Log {

    /** The shard, as its replica sees it. All are called by {@link #step}'s thread and none under a lock. */
    interface Host {
        /** Leads from now on: every read served before was at or below {@code served}. */
        void lead(Lead lead, Timestamp served) throws IOException;

        /** Leads no more. */
        void follow(String why);

        /** These were applied, in this order, while it did not lead. */
        void applied(List<LogRecord> records);

        /** More of what the sequencer sent is committed. */
        void committed();

        /** The highest stamp applied, the engine's own rows among them: a leader's clock must be past it. */
        Timestamp newest();
    }

    /** Records kept in memory for followers, so that one that is nearly up to date costs no read. */
    private static final int RECENT_BYTES = 4 << 20;
    /** How long to wait for a piece of a copy before asking again. */
    private static final long ASK_AGAIN_MILLIS = 500;
    private static final long TRIM_EVERY_MILLIS = 1_000;

    private final VersionStore store;
    private final ShardSettings settings;
    private final Peers peers;
    private final Host host;
    private final LongSupplier millis;
    private final int self;
    private final List<Integer> members;
    private final boolean alone;
    /** What a shard with one replica served before it opened. */
    private final Timestamp servedAlone;
    private final long patience;

    /** Guarded by this. */
    private final Raft raft;
    /** Guarded by this: the sequencer is forcing what it appended, so the log's file must stay as it is. */
    private boolean forcing;
    /** Guarded by this: the latest records in the log, and their size. */
    private final TreeMap<Long, Entry> recent = new TreeMap<>();
    private long recentBytes;
    private volatile Leading leading;

    // What follows is the step's own.
    /** The last write asked for and not forced yet; 0 if none. */
    private long unforced;
    /** The term it was elected in and has not begun to lead in; 0 if none. */
    private long elected;
    /** The record of its own whose commit ends what it inherited. */
    private long mark;
    private long trimAt;
    private long keptFrom;
    private VersionStore.CopyIn copyIn;
    private PeerMessage.Offer offer;
    private long heardCopyAt;
    private long askedAt;
    private volatile boolean copied;
    private final Map<Integer, Sending> sending = new HashMap<>();
    private long copies;

    // For the events.
    /** The most kept for whoever collects them; the oldest go first. */
    private static final int EVENTS = 1_000;
    /** Guarded by itself. */
    private final ArrayDeque<ReplicaEvent> events = new ArrayDeque<>();
    /** Guarded by this: the leader known, the last one there was, when it was last heard and given up, and why. */
    private int known;
    private int before;
    private long heardAt;
    private boolean heardAny;
    private long lostAt;
    private String lostWhy = "it had just started";
    /** Guarded by this: whose message led to what is being done; 0 for nobody's. */
    private int hearing;
    /** The step's own: when it was elected, had applied what it inherited, and was given the lead. */
    private long electedAt;
    private long inheritedAt;
    private long begunAt;
    private final AtomicLong slowestForce = new AtomicLong();

    /** A copy on its way to a follower. */
    private static final class Sending {
        final long id;
        final VersionStore.CopyOut out;
        boolean asked;
        long heardAt;
        long offeredAt;

        Sending(long id, VersionStore.CopyOut out, long now) {
            this.id = id;
            this.out = out;
            this.heardAt = now;
            this.offeredAt = now - ASK_AGAIN_MILLIS;
        }
    }

    /**
     * @param served at or above every read served before, if this is the only replica: it does not wait any more
     * @param millis time for elections, in milliseconds of a clock that does not go back
     * @param seed   for the random part of election times
     */
    Replica(VersionStore store, ShardSettings settings, Peers peers, Host host, Timestamp served, LongSupplier millis,
            long seed) throws IOException {
        this.store = store;
        this.settings = settings;
        this.peers = peers;
        this.host = host;
        this.millis = millis;
        this.servedAlone = served;
        Replicas r = store.replicas();
        this.self = r == null ? 1 : r.self();
        this.members = r == null ? List.of(1) : r.members();
        this.alone = members.size() == 1;
        ReplicaSettings s = settings.replica();
        Settings core = new Settings(s.heartbeatMillis(), s.electionMinMillis(), s.electionMaxMillis(),
                Settings.DEFAULT.messageBytes(), Settings.DEFAULT.window());
        this.patience = 5 * s.electionMaxMillis();
        this.heardAt = millis.getAsLong();
        this.lostAt = heardAt;
        Vote vote = store.vote();
        Terms terms;
        if (alone) {
            // Everything in its log is committed and applied, and nobody will ask for it.
            terms = new Terms(store.lastIndex(), store.lastTerm());
        } else {
            List<VersionStore.Place> known = store.terms();
            terms = new Terms(known.getFirst().index(), known.getFirst().term());
            for (VersionStore.Place p : known.subList(1, known.size())) {
                terms.addUpTo(p.index() - 1).add(p.term());
            }
            terms.addUpTo(store.lastIndex());
        }
        this.raft = new Raft(self, members, core, new Ballot(vote.term(), vote.to()), terms, store.appliedIndex(), this,
                seed, millis.getAsLong());
    }

    // ---- what the shard and its host may ask ----

    synchronized Role role() {
        return raft.role();
    }

    synchronized long term() {
        return raft.term();
    }

    /** The leader this replica knows of, itself perhaps; 0 if none. */
    synchronized int leader() {
        return raft.leader();
    }

    int self() {
        return self;
    }

    /** The last record in the log. */
    synchronized long last() {
        return raft.last();
    }

    /** Where it stands. */
    synchronized Replication replication() {
        List<Replication.Follower> followers = new ArrayList<>();
        long now = millis.getAsLong();
        for (Raft.Follower f : raft.followers()) {
            followers.add(new Replication.Follower(f.id(), f.match(), Math.max(0, now - f.heard()), f.needsCopy()));
        }
        Leading l = leading;
        return new Replication(self, members, l != null && l.over == null, raft.role() == Role.LEADER, raft.term(),
                raft.leader(), raft.last(), store.appliedIndex(), followers);
    }

    /** What happened since this was last asked, the first first. None are kept for one that is alone. */
    List<ReplicaEvent> events() {
        synchronized (events) {
            List<ReplicaEvent> all = List.copyOf(events);
            events.clear();
            return all;
        }
    }

    void event(ReplicaEvent e) {
        if (alone) {
            return;
        }
        synchronized (events) {
            if (events.size() == EVENTS) {
                events.removeFirst();
            }
            events.addLast(e);
        }
    }

    /** The longest force of the log since this was last asked, in microseconds. */
    long slowestForce() {
        return slowestForce.getAndSet(0);
    }

    private long forced(long nanos) {
        slowestForce.accumulateAndGet(nanos / 1_000, Math::max);
        return nanos / 1_000_000;
    }

    /** Guarded by this: what a change means to whoever watches. */
    private void changed(Output.Change c) {
        long now = millis.getAsLong();
        if (known != 0 && c.leader() != known) {
            before = known;
            lostAt = now;
            lostWhy = c.why() == null ? "it leads no more" : c.why();
            if (known == self) {
                heardAt = now;
                heardAny = true;
            }
        }
        if (c.role() == Role.CANDIDATE) {
            event(new ReplicaEvent.Stood(self, c.term(), heardAny ? now - heardAt : -1));
        }
        if (c.leader() != known && c.leader() != 0 && c.leader() != self) {
            event(new ReplicaEvent.Follows(c.leader(), c.term()));
        }
        known = c.leader();
    }

    /**
     * The replica that would take the lead if asked to (slice 7, W7): {@code to}, or with 0 the one furthest along of
     * those that answer.
     *
     * @throws EngineException if it could not take it, since it is not there, silent or too far behind
     */
    synchronized int mayTake(int to) {
        if (alone) {
            throw new EngineException("the lead was not handed over: this shard has one replica");
        }
        if (to == self) {
            throw new EngineException("the lead was not handed over: replica " + self + " has it");
        }
        long now = millis.getAsLong();
        long quiet = settings.replica().electionMinMillis();
        Raft.Follower best = null;
        String not = null;
        for (Raft.Follower f : raft.followers()) {
            if (to != 0 && f.id() != to) {
                continue;
            }
            if (now - f.heard() >= quiet) {
                not = "replica " + f.id() + " has not answered for " + (now - f.heard()) + " ms";
            } else if (f.needsCopy()) {
                not = "replica " + f.id() + " is too far behind for the log, and is being sent a copy of the store";
            } else if (best == null || f.match() > best.match()) {
                best = f;
            }
        }
        if (best == null) {
            throw new EngineException("the lead was not handed over: "
                    + (not == null ? "there is no replica " + to : not));
        }
        return best.id();
    }

    /**
     * Hands the lead over to replica {@code to}, once that has all there is: this one decides nothing more. The new
     * leader waits out this one's lease, as after any change of leader. If {@code to} does not take the lead within the
     * longest election time, this one leads again.
     */
    void handOver(int to, String by) throws IOException {
        synchronized (this) {
            Leading l = leading;
            if (l == null || l.over != null || !raft.accepts()) {
                throw new NotLeader("this replica does not lead the shard", false);
            }
            done(raft.step(millis.getAsLong(), new Input.HandOver(to)));
            l.over = "it hands the lead over to replica " + to + ", as " + by + " asked";
            before = self;
            lostAt = millis.getAsLong();
            heardAt = lostAt;
            heardAny = true;
            lostWhy = l.over;
        }
    }

    /** Whether a copy of the leader's store has taken this one's place: the shard is to be closed and opened again. */
    boolean copied() {
        return copied;
    }

    /** The lead this replica has, for a shard that gave it up without its replica having lost it. */
    Lead again() {
        leading = new Leading();
        return leading;
    }

    /** When {@link #step} is to be called at the latest, by the clock given; {@link Long#MAX_VALUE} for never. */
    long wakeAt() {
        if (copied) {
            return Long.MAX_VALUE;
        }
        Leading l = leading;
        if (l != null && l.over != null) {
            return millis.getAsLong();
        }
        long at;
        synchronized (this) {
            at = raft.wakeAt();
        }
        if (elected != 0 && inherited()) {
            at = Math.min(at, millis.getAsLong() + 1
                    + Math.max(0, clearAt() - settings.clock().nowMicros()) / 1_000);
        }
        return at;
    }

    // ---- the step ----

    /**
     * Takes what was heard and what the time asks for, and does what follows from it: one force, however much was
     * heard. For a message that is not for this replica, or not from one of the others, the caller answers.
     */
    void step(List<PeerMessage> heard) throws IOException {
        if (copied) {
            return;
        }
        ended();
        for (PeerMessage m : heard) {
            switch (m) {
                case PeerMessage.Core(Message c) -> take(new Input.Heard(c));
                case PeerMessage.Offer o -> offered(o);
                case PeerMessage.Ask a -> asked(a);
                case PeerMessage.Piece p -> piece(p);
            }
            if (copied) {
                return;
            }
        }
        boolean due;
        synchronized (this) {
            due = millis.getAsLong() >= raft.wakeAt();
        }
        if (due) {
            take(new Input.Tick());
        }
        force();
        begin();
        if (!alone) {
            copies();
            trim();
        }
    }

    /** One input for the core, and all it asks for but the force, which may wait for more. */
    private void take(Input in) throws IOException {
        synchronized (this) {
            Message heard = in instanceof Input.Heard(Message m) ? m : null;
            if (heard instanceof Message.AskVote a && !a.trial() && a.term() > raft.term()) {
                event(new ReplicaEvent.Stood(a.from(), a.term(), heardAny ? millis.getAsLong() - heardAt : -1));
            }
            Output o = raft.step(millis.getAsLong(), in);
            if (heard instanceof Message.Append && raft.leader() == heard.from()) {
                heardAt = millis.getAsLong();
                heardAny = true;
            }
            if (o.write() != null) {
                while (forcing) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted while the log was being forced", e);
                    }
                }
                unforced = o.write().number();
            }
            hearing = heard == null ? 0 : heard.from();
            done(o);
            hearing = 0;
            if (raft.role() != Role.LEADER || raft.term() != elected) {
                elected = 0;
            }
            Leading l = leading;
            if (raft.accepts() && elected == 0 && (l == null || l.over != null)) {
                elected();
            }
        }
        ended();
        apply();
    }

    /** Guarded by this: the vote, the messages, the records, in that order. Answers where the records are. */
    private List<LogPosition> done(Output o) throws IOException {
        if (o.ballot() != null) {
            store.vote(new Vote(o.ballot().term(), o.ballot().to()));
        }
        if (o.change() != null) {
            changed(o.change());
        }
        Leading l = leading;
        if (l != null && l.over == null) {
            if (raft.role() == Role.LEADER && raft.term() == l.term) {
                l.committed(raft.committed());
            } else {
                l.over = o.change() == null || o.change().why() == null ? "another replica may lead" : o.change().why();
            }
        }
        for (Message m : o.messages()) {
            peers.send(new PeerMessage.Core(m));
        }
        if (o.write() == null) {
            return List.of();
        }
        if (o.write().from() <= store.lastIndex()) {
            store.replaceFrom(o.write().from(), o.write().entries().getFirst().term());
            for (Entry e : recent.tailMap(o.write().from(), true).values()) {
                recentBytes -= e.payload().length;
            }
            recent.tailMap(o.write().from(), true).clear();
        }
        List<LogPosition> at = new ArrayList<>(o.write().entries().size());
        for (Entry e : o.write().entries()) {
            at.add(store.append(e.index(), e.term(), e.type(), e.payload()));
            if (!alone) {
                recent.put(e.index(), e);
                recentBytes += e.payload().length;
            }
        }
        while (recentBytes > RECENT_BYTES) {
            recentBytes -= recent.pollFirstEntry().getValue().payload().length;
        }
        return at;
    }

    /** Forces what was written since the last, and tells the core, which may answer or call more committed. */
    private void force() throws IOException {
        while (unforced != 0) {
            long number = unforced;
            unforced = 0;
            long from = System.nanoTime();
            store.force();
            forced(System.nanoTime() - from);
            take(new Input.Forced(number));
        }
    }

    /** Tells the shard if its lead is over, which the sequencer's thread may have found. */
    private void ended() {
        Leading l = leading;
        if (l != null && l.over != null) {
            host.follow(l.over);
            leading = null;
            event(new ReplicaEvent.Stopped(l.term, l.over));
        }
    }

    /** Applies what is committed. Not while it leads: the sequencer does, and answers its commits. */
    private void apply() throws IOException {
        if (leading != null) {
            if (leading.committed > leading.told) {
                if (begunAt != 0) {
                    leads(leading.term);
                    begunAt = 0;
                }
                leading.told = leading.committed;
                host.committed();
            }
            return;
        }
        long to;
        synchronized (this) {
            to = raft.committed();
        }
        if (to > store.appliedIndex()) {
            host.applied(store.applyUpTo(to));
        }
    }

    // ---- taking over ----

    /**
     * Guarded by this: it was just elected. Its first record is a lease that reaches no further than those before it,
     * which commits what it inherited.
     */
    private void elected() throws IOException {
        elected = raft.term();
        electedAt = millis.getAsLong();
        inheritedAt = 0;
        begunAt = 0;
        mark = raft.last();
        if (!alone) {
            Output o = raft.step(millis.getAsLong(), new Input.Propose(List.of(new Input.Item(LogFormat.LEASE,
                    new LeaseRecord(store.highestLease(), self).encode()))));
            mark = raft.last();
            unforced = o.write().number();
            done(o);
        }
    }

    /** Whether everything it inherited is committed and applied. */
    boolean inherited() {
        return store.appliedIndex() >= mark;
    }

    /** When its clock, in microseconds, is past every read another may have served and every commit there is. */
    long clearAt() {
        return alone ? 0 : 1 + Math.max(store.lease().wallMicros() + settings.maxOffsetMicros(),
                host.newest().wallMicros());
    }

    /** At or above every read served before it leads. */
    Timestamp served() {
        return alone ? servedAlone : store.lease();
    }

    /** Says how it came to lead, now that its first batch is committed. */
    private void leads(long term) {
        long now = millis.getAsLong();
        synchronized (this) {
            event(new ReplicaEvent.Leads(term, before, lostWhy, lostAt - heardAt, electedAt - lostAt,
                    inheritedAt - electedAt, begunAt - inheritedAt, now - begunAt));
        }
    }

    /** Begins to lead, if it was elected and nothing stands in the way any more. */
    private void begin() throws IOException {
        if (elected == 0 || !inherited()) {
            return;
        }
        if (inheritedAt == 0) {
            inheritedAt = millis.getAsLong();
        }
        if (settings.clock().nowMicros() < clearAt()) {
            return;
        }
        Leading l;
        synchronized (this) {
            if (!raft.accepts() || raft.term() != elected) {
                return;
            }
            l = new Leading();
            leading = l;
            elected = 0;
        }
        begunAt = alone ? 0 : millis.getAsLong();
        host.lead(l, served());
    }

    /** A batch sent: its last record, and when. */
    private record Sent(long last, long at) {
    }

    private final class Leading implements Lead {
        final long term;
        volatile long last;
        volatile long committed;
        /** Why it is over; {@code null} while it is not. */
        volatile String over;
        /** Up to where the shard was told; the step's. */
        long told;
        /** Guarded by the replica: what was sent and is not committed. */
        final ArrayDeque<Sent> sent = new ArrayDeque<>();
        /** Guarded by the replica: how long the last force took. */
        long forced;

        Leading() {
            synchronized (Replica.this) {
                term = raft.term();
                last = raft.last();
                committed = raft.committed();
                told = committed;
            }
        }

        /** Guarded by the replica: up to where records are committed. */
        void committed(long to) {
            if (to == committed) {
                return;
            }
            committed = to;
            long now = alone ? 0 : millis.getAsLong();
            for (Sent s; (s = sent.peekFirst()) != null && s.last <= to; sent.removeFirst()) {
                if (now - s.at >= settings.replica().slowMillis()) {
                    event(new ReplicaEvent.SlowBatch(now - s.at, hearing, forced));
                }
            }
        }

        @Override
        public int self() {
            return self;
        }

        @Override
        public List<LogPosition> append(List<Record> records) throws IOException {
            List<Input.Item> items = new ArrayList<>(records.size());
            for (Record r : records) {
                items.add(switch (r) {
                    case Commit(var c) -> new Input.Item(LogFormat.COMMIT, c.encode());
                    case Lease(var l) -> new Input.Item(LogFormat.LEASE, l.encode());
                });
            }
            List<LogPosition> at;
            long number;
            synchronized (Replica.this) {
                if (over != null || !raft.accepts()) {
                    throw new NotLeader(over != null ? over : "the lead is being handed over", false);
                }
                Output o = raft.step(millis.getAsLong(), new Input.Propose(items));
                last = o.write().from() + items.size() - 1;
                if (!alone) {
                    sent.addLast(new Sent(last, millis.getAsLong()));
                }
                at = done(o);
                number = o.write().number();
                forcing = true;
            }
            long from = System.nanoTime();
            try {
                store.force();
            } finally {
                long took = forced(System.nanoTime() - from);
                synchronized (Replica.this) {
                    forced = took;
                    forcing = false;
                    Replica.this.notifyAll();
                }
            }
            synchronized (Replica.this) {
                done(raft.step(millis.getAsLong(), new Input.Forced(number)));
            }
            return at;
        }

        @Override
        public long last() {
            return last;
        }

        @Override
        public long committed() {
            return committed;
        }
    }

    // ---- the log, for the others ----

    /** What the core asks for a follower that lacks it: from memory, or else from disk. */
    @Override
    public List<Entry> read(long from, long to, int bytes) {
        List<Entry> out = new ArrayList<>();
        if (recent.containsKey(from)) {
            long size = 0;
            for (Entry e : recent.subMap(from, true, to, true).values()) {
                if (!out.isEmpty() && size + e.payload().length > bytes) {
                    break;
                }
                out.add(e);
                size += e.payload().length;
            }
            return out;
        }
        try {
            for (LogRecord r : store.readLog(from, to, bytes)) {
                out.add(new Entry(r.index(), r.term(), r.type(), r.payload()));
            }
        } catch (IOException e) {
            return List.of();                       // asked again at the next heartbeat, or a copy goes instead
        }
        return out;
    }

    /**
     * Lets go of log that nothing here needs and every follower has. One that is down holds it back, up to
     * {@code knowledge.replica.keep}; past that it will need a copy.
     */
    private void trim() throws IOException {
        long now = millis.getAsLong();
        if (now < trimAt) {
            return;
        }
        trimAt = now + TRIM_EVERY_MILLIS;
        long low = Long.MAX_VALUE;
        synchronized (this) {
            for (Raft.Follower f : raft.followers()) {
                low = Math.min(low, f.match() + 1);
            }
        }
        long from = store.logNeeded();
        if (low != Long.MAX_VALUE) {
            from = Math.min(from, Math.max(store.segmentOf(low), store.logWithin(settings.replica().keepBytes())));
        }
        if (from <= keptFrom) {
            return;
        }
        long first = store.firstIndexOf(from);
        if (first == Long.MAX_VALUE || first - 1 > store.appliedIndex()) {
            return;
        }
        take(new Input.Dropped(first - 1));         // before the files go, so the core never asks for what is gone
        keptFrom = from;
        store.keepLogFrom(from);
    }

    // ---- copies ----

    /** Offers a copy to every follower that needs one, gives up those not asked for, and asks again for its own. */
    private void copies() throws IOException {
        long now = millis.getAsLong();
        List<Integer> need = new ArrayList<>();
        synchronized (this) {
            for (Raft.Follower f : raft.followers()) {
                if (f.needsCopy()) {
                    need.add(f.id());
                }
            }
        }
        for (Iterator<Map.Entry<Integer, Sending>> it = sending.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, Sending> e = it.next();
            if (!need.contains(e.getKey()) || now - e.getValue().heardAt > patience) {
                e.getValue().out.close();
                it.remove();
            }
        }
        for (int to : need) {
            Sending s = sending.get(to);
            if (s == null) {
                VersionStore.CopyOut out = store.copyOut();
                if (out == null) {
                    continue;
                }
                copies = Math.max(copies + 1, settings.clock().nowMicros());
                s = new Sending(copies, out, now);
                sending.put(to, s);
                event(new ReplicaEvent.Copying(to, sum(out.sizes())));
            }
            if (!s.asked && now - s.offeredAt >= ASK_AGAIN_MILLIS) {
                s.offeredAt = now;
                peers.send(new PeerMessage.Offer(self, to, s.id, s.out.index(), s.out.term(), s.out.lease(),
                        s.out.sizes()));
            }
        }
        if (copyIn != null) {
            if (now - heardCopyAt > patience || !wanted(offer)) {
                dropCopy();
            } else if (now - askedAt >= ASK_AGAIN_MILLIS) {
                ask();
            }
        }
    }

    private void asked(PeerMessage.Ask a) throws IOException {
        Sending s = sending.get(a.from());
        if (s == null || s.id != a.copy() || a.file() < 0 || a.file() >= s.out.sizes().size() || a.offset() < 0) {
            return;
        }
        s.asked = true;
        s.heardAt = millis.getAsLong();
        byte[] bytes = s.out.read(a.file(), a.offset(), Settings.DEFAULT.messageBytes());
        if (bytes.length > 0) {
            peers.send(new PeerMessage.Piece(self, a.from(), s.id, a.file(), a.offset(), bytes));
        }
    }

    private synchronized boolean wanted(PeerMessage.Offer o) {
        return raft.wantsCopy(o.index(), o.term());
    }

    private void offered(PeerMessage.Offer o) throws IOException {
        if (!wanted(o) || offer != null && offer.from() == o.from() && offer.copy() >= o.copy()) {
            return;
        }
        dropCopy();
        offer = o;
        heardCopyAt = millis.getAsLong();
        copyIn = store.copyIn(o.index(), o.term(), o.lease(), o.sizes());
        next();
    }

    private void piece(PeerMessage.Piece p) throws IOException {
        if (copyIn == null || p.from() != offer.from() || p.copy() != offer.copy() || p.file() != copyIn.file()
                || p.offset() != copyIn.offset()) {
            return;
        }
        heardCopyAt = millis.getAsLong();
        try {
            copyIn.write(p.bytes());
        } catch (StoreCorruptedException e) {
            dropCopy();                             // another is offered
            return;
        }
        next();
    }

    /** Asks for the next piece, or puts the copy in place if there is none. */
    private void next() throws IOException {
        if (!copyIn.complete()) {
            ask();
            return;
        }
        if (!wanted(offer)) {
            dropCopy();
            return;
        }
        try {
            copyIn.finish();
            copied = true;
            event(new ReplicaEvent.Copied(offer.from(), sum(offer.sizes())));
        } catch (StoreCorruptedException e) {
            dropCopy();                             // another is offered
        }
    }

    private static long sum(List<Long> sizes) {
        return sizes.stream().mapToLong(Long::longValue).sum();
    }

    private void ask() {
        askedAt = millis.getAsLong();
        peers.send(new PeerMessage.Ask(self, offer.from(), offer.copy(), copyIn.file(), copyIn.offset()));
    }

    private void dropCopy() throws IOException {
        if (copyIn != null) {
            copyIn.close();
            copyIn = null;
            offer = null;
        }
    }

    /** Lets go of the segments held for copies, and of a copy that is not whole. The store is closed next. */
    void close() throws IOException {
        sending.values().forEach(s -> s.out.close());
        sending.clear();
        if (!copied) {
            dropCopy();
        }
    }
}
