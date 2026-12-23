package dev.vexelray.knowledge.raft;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * One replica's part in Raft (Ongaro and Ousterhout, 2014): electing a leader, copying its log, and saying what is
 * committed. {@link #step} is a function of the state and the input, so the same inputs give the same outputs. It names
 * no file, link, clock or thread; {@link Output} says what the host owes it.
 *
 * <p>As published, with these additions:
 * <ul>
 *   <li>a replica asks whether it could win before it raises the term ({@link Message.AskVote#trial}), and is told no
 *       by any that hears a leader;</li>
 *   <li>a leader that hears from no majority steps down;</li>
 *   <li>a follower that refuses says where its log's last term begins, so a leader goes back a term at a time;</li>
 *   <li>records go out before the last ones are answered, up to {@link Settings#window} messages;</li>
 *   <li>a leader can hand over;</li>
 *   <li><b>a replica calls a record committed only once it is on its own disk too,</b> so what it has applied is never
 *       ahead of its log after a crash.</li>
 * </ul>
 *
 * <p>The set of replicas is fixed (slice 7 plan N-7). One alone elects itself at its first step and asks for no ticks.
 *
 * <p><b>A new leader must propose a record of its own at once.</b> Until one of its term is committed, it does not know
 * which of the records it inherited are. Not thread-safe.
 */
public final class Raft {

    /** What a leader knows of a follower. */
    private static final class Peer {
        final int id;
        /** Its log is this one's up to here, and forced. */
        long match;
        /** The next record to send. */
        long next;
        /** Not known where its log and this one part: one message at a time, until one matches. */
        boolean probing = true;
        /** While {@link #probing}: that message is out. */
        boolean asked;
        /** The last index of each message with records that is out. */
        final Deque<Long> out = new ArrayDeque<>();
        /** When it last answered. */
        long heard;

        Peer(int id, long next, long heard) {
            this.id = id;
            this.next = next;
            this.heard = heard;
        }
    }

    /** A write asked for and not known to be forced; {@code last} falls if a later one replaces its end. */
    private static final class Pending {
        final long number;
        long last;

        Pending(long number, long last) {
            this.number = number;
            this.last = last;
        }
    }

    /**
     * A follower as its leader sees it.
     *
     * @param match     up to where its log is known to be the leader's, and forced
     * @param heard     when it last answered
     * @param needsCopy it lacks records the leader no longer keeps, so it needs a copy of the applied state
     */
    public record Follower(int id, long match, long heard, boolean needsCopy) {
    }

    private final int self;
    private final int[] others;
    private final Settings settings;
    private final Log log;
    private long random;

    private long term;
    private int votedFor;
    private Role role = Role.FOLLOWER;
    private int leader;

    private final Terms terms;
    /** Records up to here are on this replica's disk. */
    private long durable;
    /** Those after {@link #durable}. */
    private final ArrayList<Entry> tail = new ArrayList<>();
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private long writes;
    /** Known to be committed, here or anywhere. */
    private long committed;

    private long now;
    /** When a follower or a candidate asks for votes. */
    private long electAt;
    private long heardLeader;

    /** A follower's: up to where its log is known to be its leader's of this term, forced or not. */
    private long matched;

    /** Those that granted, this replica included; {@code null} when it asks for none. */
    private TreeSet<Integer> votes;
    private boolean trial;

    private final TreeMap<Integer, Peer> peers = new TreeMap<>();
    private long beatAt;
    private int handingTo;
    private long handingUntil;

    // The step's output.
    private Ballot saved;
    private final List<Message> messages = new ArrayList<>();
    private Output.Write write;
    private String why;
    private Role wasRole;
    private long wasTerm;
    private int wasLeader;

    /**
     * @param self      this replica's number
     * @param members   the numbers of all replicas, this one's included; each 1 or more
     * @param ballot    as last forced; term 0 if never
     * @param terms     the terms of the log's records, all of them on disk. The core keeps it
     * @param committed up to where they are known to be committed: what the applied state on disk holds
     * @param seed      for the random part of election times; it should differ between replicas
     * @param now       the time, in milliseconds of any clock that does not go back
     */
    public Raft(int self, List<Integer> members, Settings settings, Ballot ballot, Terms terms, long committed, Log log,
                long seed, long now) {
        TreeSet<Integer> all = new TreeSet<>(members);
        if (all.size() != members.size() || !all.contains(self) || all.first() < 1) {
            throw new IllegalArgumentException("replica " + self + " of " + members);
        }
        if (committed < terms.base() || committed > terms.last()) {
            throw new IllegalArgumentException("committed up to " + committed + ", where the log has " + terms);
        }
        all.remove(self);
        this.self = self;
        this.others = all.stream().mapToInt(Integer::intValue).toArray();
        this.settings = settings;
        this.log = log;
        this.random = seed;
        this.term = Math.max(ballot.term(), terms.lastTerm());
        this.votedFor = ballot.term() == term ? ballot.to() : 0;
        this.terms = terms;
        this.durable = terms.last();
        this.committed = committed;
        this.now = now;
        this.electAt = others.length == 0 ? now : now + electionTime();
        this.saved = new Ballot(term, votedFor);
    }

    // ---- what the host may ask ----

    public Role role() {
        return role;
    }

    public long term() {
        return term;
    }

    /** The leader this replica knows of, itself perhaps; 0 if none. */
    public int leader() {
        return leader;
    }

    /** Whether records may be proposed: it leads and is not handing over. */
    public boolean accepts() {
        return role == Role.LEADER && handingTo == 0;
    }

    /** Up to where records are committed and on this replica's disk. */
    public long committed() {
        return Math.min(committed, durable);
    }

    /** The last record in the log, forced or not. */
    public long last() {
        return terms.last();
    }

    /** The term of the record at {@code index}. */
    public long termAt(long index) {
        return terms.at(index);
    }

    /** When the next {@link Input.Tick} is due; {@link Long#MAX_VALUE} for never. */
    public long wakeAt() {
        if (others.length == 0) {
            return role == Role.LEADER ? Long.MAX_VALUE : now;
        }
        return role == Role.LEADER ? beatAt : electAt;
    }

    /** What a leader knows of its followers; none if it does not lead. */
    public List<Follower> followers() {
        return peers.values().stream().map(p -> new Follower(p.id, p.match, p.heard, p.next <= terms.base())).toList();
    }

    /**
     * Whether a copy of a leader's state, up to the record {@code index} of {@code term}, is of use: this replica
     * follows, and does not have that record. What its log has beyond is then not committed.
     */
    public boolean wantsCopy(long index, long term) {
        return role != Role.LEADER && index > committed && (index > terms.last() || terms.at(index) != term);
    }

    // ---- the step ----

    /**
     * Takes one input.
     *
     * @param now   the time. An earlier one than before counts as no time passing
     * @throws IllegalStateException if the log and what is said to be committed contradict each other, or records are
     *                               proposed where {@link #accepts()} is false: the host must stop
     */
    public Output step(long now, Input input) {
        this.now = Math.max(this.now, now);
        messages.clear();
        write = null;
        why = null;
        wasRole = role;
        wasTerm = term;
        wasLeader = leader;
        switch (input) {
            case Input.Tick t -> {
            }
            case Input.Heard h -> hear(h.message());
            case Input.Propose p -> propose(p.items());
            case Input.Forced f -> forced(f.write());
            case Input.Dropped d -> drop(d.index());
            case Input.Copied c -> copied(c.index(), c.term());
            case Input.HandOver h -> handOver(h.to());
        }
        tick();

        Ballot ballot = new Ballot(term, votedFor);
        boolean voted = !ballot.equals(saved);
        saved = ballot;
        boolean changed = role != wasRole || term != wasTerm || leader != wasLeader;
        return new Output(voted ? ballot : null, List.copyOf(messages), write, committed(),
                changed ? new Output.Change(role, term, leader, why) : null);
    }

    private void tick() {
        if (role == Role.LEADER) {
            if (now < beatAt) {
                return;
            }
            if (handingTo != 0 && now >= handingUntil) {
                handingTo = 0;
            }
            int near = 1;
            for (Peer p : peers.values()) {
                near += now - p.heard < settings.electionMaxMillis() ? 1 : 0;
            }
            if (near < quorum()) {
                follow(0, "it heard from no majority for " + settings.electionMaxMillis() + " ms");
                return;
            }
            beatAt = others.length == 0 ? Long.MAX_VALUE : now + settings.heartbeatMillis();
            for (Peer p : peers.values()) {
                p.asked = false;
                send(p, true);
            }
            tellHandover();
        } else if (now >= electAt) {
            if (others.length == 0) {
                stand("it is the only replica");
            } else {
                sound();
            }
        }
    }

    // ---- elections ----

    private int quorum() {
        return (others.length + 1) / 2 + 1;
    }

    private long electionTime() {
        // SplitMix64: enough to keep replicas from asking together, and the same for the same seed.
        long z = random += 0x9E3779B97F4A7C15L;
        z = (z ^ z >>> 30) * 0xBF58476D1CE4E5B9L;
        z = (z ^ z >>> 27) * 0x94D049BB133111EBL;
        z ^= z >>> 31;
        return settings.electionMinMillis()
                + Math.floorMod(z, settings.electionMaxMillis() - settings.electionMinMillis() + 1);
    }

    /** Becomes, or stays, a follower in this term, of {@code of} if not 0. */
    private void follow(int of, String because) {
        if (role != Role.FOLLOWER || leader != of) {
            why = because;
        }
        if (role == Role.LEADER) {
            // Its log is as it was, but no leader's of this term any more.
            peers.clear();
            handingTo = 0;
        }
        role = Role.FOLLOWER;
        leader = of;
        votes = null;
        electAt = now + electionTime();
    }

    /** Goes to a later term. */
    private void raise(long to, String because) {
        long was = electAt;
        boolean led = role == Role.LEADER;
        term = to;
        votedFor = 0;
        matched = 0;
        follow(0, because);
        why = because;
        if (!led) {
            electAt = was;                    // a term says nothing of a leader: only hearing one, or voting, waits
        }
    }

    /** Asks the others whether it could win. */
    private void sound() {
        follow(0, "it heard no leader");
        votes = new TreeSet<>(List.of(self));
        trial = true;
        ask();
    }

    /** Raises the term and asks for votes. */
    private void stand(String because) {
        raise(term + 1, because);
        votedFor = self;
        role = Role.CANDIDATE;
        votes = new TreeSet<>(List.of(self));
        trial = false;
        electAt = now + electionTime();
        ask();
        count();
    }

    private void ask() {
        for (int p : others) {
            messages.add(new Message.AskVote(self, p, term, trial, terms.last(), terms.lastTerm()));
        }
    }

    private void count() {
        if (votes.size() < quorum()) {
            return;
        }
        if (trial) {
            stand("a majority would vote for it");
            return;
        }
        role = Role.LEADER;
        leader = self;
        why = others.length == 0 ? "it is the only replica" : "replicas " + votes + " voted for it";
        votes = null;
        peers.clear();
        for (int p : others) {
            peers.put(p, new Peer(p, terms.last() + 1, now));
        }
        beatAt = now;                         // tick() sends the first heartbeat in this very step
    }

    // ---- messages ----

    private void hear(Message m) {
        if (m.to() != self || Arrays.binarySearch(others, m.from()) < 0) {
            throw new IllegalArgumentException("replica " + self + " beside " + Arrays.toString(others)
                    + " was given a message from " + m.from() + " to " + m.to());
        }
        if (m.term() > term) {
            raise(m.term(), "replica " + m.from() + " is in term " + m.term());
        } else if (m.term() < term) {
            // Say so to whoever waits for an answer; an answer that is late itself says nothing.
            switch (m) {
                case Message.AskVote a -> messages.add(new Message.Voted(self, a.from(), term, a.trial(), false));
                case Message.Append a -> messages.add(new Message.Appended(self, a.from(), term, false, a.prevIndex(), 0));
                case Message.Voted v -> { }
                case Message.Appended a -> { }
                case Message.StandNow s -> { }
            }
            return;
        }
        switch (m) {
            case Message.AskVote a -> askedForVote(a);
            case Message.Voted v -> voted(v);
            case Message.Append a -> append(a);
            case Message.Appended a -> appended(a);
            case Message.StandNow s -> {
                if (role == Role.FOLLOWER) {
                    stand("replica " + s.from() + " hands over to it");
                }
            }
        }
    }

    private void askedForVote(Message.AskVote a) {
        boolean upToDate = a.lastTerm() > terms.lastTerm()
                || a.lastTerm() == terms.lastTerm() && a.lastIndex() >= terms.last();
        boolean granted;
        if (a.trial()) {
            boolean led = role == Role.LEADER || leader != 0 && now - heardLeader < settings.electionMinMillis();
            granted = upToDate && !led;
        } else {
            granted = upToDate && (votedFor == a.from() || votedFor == 0 && role == Role.FOLLOWER);
            if (granted) {
                votedFor = a.from();
                electAt = now + electionTime();
            }
        }
        messages.add(new Message.Voted(self, a.from(), term, a.trial(), granted));
    }

    private void voted(Message.Voted v) {
        if (votes != null && v.trial() == trial && v.granted()) {
            votes.add(v.from());
            count();
        }
    }

    // ---- following ----

    private void append(Message.Append a) {
        if (role == Role.LEADER) {
            throw new IllegalStateException("replicas " + self + " and " + a.from() + " both lead term " + term);
        }
        follow(a.from(), "replica " + a.from() + " leads");
        heardLeader = now;
        if (a.prevIndex() > terms.last()) {
            refuse(a, terms.last() + 1);
            return;
        }
        if (a.prevIndex() >= terms.base() && terms.at(a.prevIndex()) != a.prevTerm()) {
            refuse(a, Math.max(terms.firstOfTerm(a.prevIndex()), committed + 1));
            return;
        }
        int same = 0;                         // records it has, or had: those up to the base are committed
        for (Entry e : a.entries()) {
            if (e.index() > terms.last() || e.index() > terms.base() && terms.at(e.index()) != e.term()) {
                break;
            }
            same++;
        }
        List<Entry> fresh = a.entries().subList(same, a.entries().size());
        if (!fresh.isEmpty()) {
            add(fresh);
        }
        matched = Math.max(matched, a.end());
        committed = Math.max(committed, Math.min(a.committed(), matched));
        if (fresh.isEmpty()) {
            answer(a.prevIndex());            // otherwise once they are on disk
        }
    }

    private void refuse(Message.Append a, long before) {
        messages.add(new Message.Appended(self, a.from(), term, false, a.prevIndex(), before));
    }

    private void answer(long prev) {
        messages.add(new Message.Appended(self, leader, term, true, prev, Math.min(matched, durable)));
    }

    // ---- leading ----

    private void appended(Message.Appended a) {
        Peer p = peers.get(a.from());
        if (p == null) {
            return;                           // it does not lead any more
        }
        p.heard = now;
        if (a.matches()) {
            p.match = Math.max(p.match, a.index());
            p.next = Math.max(p.next, Math.max(a.prev(), p.match) + 1);
            p.probing = false;
            while (!p.out.isEmpty() && p.out.peekFirst() <= p.match) {
                p.out.removeFirst();
            }
            commit();
            send(p, false);
            tellHandover();
        } else if (a.prev() > p.match && a.prev() < p.next) {
            // Anything else is late: it answers what was settled since.
            p.next = Math.max(p.match + 1, Math.min(a.prev(), a.index()));
            p.probing = true;
            p.asked = false;
            p.out.clear();
            send(p, false);
        }
    }

    /** Sends {@code p} what it lacks, as far as the window goes, and if there is nothing and {@code beat}, a heartbeat. */
    private void send(Peer p, boolean beat) {
        boolean sent = false;
        while (p.next > terms.base() && p.next <= terms.last()
                && (p.probing ? !p.asked : p.out.size() < settings.window())) {
            List<Entry> entries = read(p.next);
            if (entries.isEmpty()) {
                break;
            }
            append(p, p.next - 1, entries);
            sent = true;
            if (p.probing) {
                p.asked = true;
            } else {
                p.next = entries.getLast().index() + 1;
                p.out.addLast(p.next - 1);
            }
        }
        if (beat && !sent) {
            // To one that needs a copy, from the base: it matches as soon as the copy is in place.
            append(p, Math.max(p.next - 1, terms.base()), List.of());
        }
    }

    private void append(Peer p, long prev, List<Entry> entries) {
        messages.add(new Message.Append(self, p.id, term, prev, terms.at(prev), committed, entries));
    }

    /** Records from {@code from} on, for one message. */
    private List<Entry> read(long from) {
        if (from <= durable) {
            List<Entry> found = log.read(from, durable, settings.messageBytes());
            for (int i = 0; i < found.size(); i++) {
                Entry e = found.get(i);
                if (e.index() != from + i || e.index() > durable || e.term() != terms.at(e.index())) {
                    throw new IllegalStateException("the log answered " + e + " for " + (from + i));
                }
            }
            return found;
        }
        int at = (int) (from - durable - 1);
        int to = at;
        long bytes = 0;
        while (to < tail.size() && (to == at || bytes + tail.get(to).payload().length <= settings.messageBytes())) {
            bytes += tail.get(to++).payload().length;
        }
        return List.copyOf(tail.subList(at, to));
    }

    private void propose(List<Input.Item> items) {
        if (!accepts()) {
            throw new IllegalStateException("replica " + self + " does not take records: it is " + role
                    + (handingTo != 0 ? ", handing over to " + handingTo : ""));
        }
        if (items.isEmpty()) {
            return;
        }
        List<Entry> entries = new ArrayList<>(items.size());
        for (Input.Item i : items) {
            entries.add(new Entry(terms.last() + 1 + entries.size(), term, i.type(), i.payload()));
        }
        add(entries);
        for (Peer p : peers.values()) {
            send(p, false);
        }
    }

    /** Counts the replicas that have forced a record of this term; those before it are committed with it. */
    private void commit() {
        long[] has = new long[others.length + 1];
        int i = 0;
        has[i++] = durable;
        for (Peer p : peers.values()) {
            has[i++] = p.match;
        }
        Arrays.sort(has);
        long majority = has[has.length - quorum()];
        if (majority > committed && terms.at(majority) == term) {
            committed = majority;
        }
    }

    // ---- the log ----

    /** Adds records to the log in place of any from the first one's index on, and asks for the write. */
    private void add(List<Entry> entries) {
        long from = entries.getFirst().index();
        if (from <= terms.last()) {
            if (from <= committed) {
                throw new IllegalStateException("replica " + leader + " has another record at " + from
                        + " than this one, whose log is committed up to " + committed);
            }
            terms.cut(from);
            int keep = (int) Math.max(0, from - durable - 1);
            tail.subList(Math.min(keep, tail.size()), tail.size()).clear();
            durable = Math.min(durable, from - 1);
            for (Pending p : pending) {
                p.last = Math.min(p.last, from - 1);
            }
        }
        for (Entry e : entries) {
            if (e.index() != terms.last() + 1) {
                throw new IllegalStateException("record " + e + " after " + terms.last());
            }
            terms.add(e.term());
        }
        tail.addAll(entries);
        write = new Output.Write(++writes, from, Collections.unmodifiableList(new ArrayList<>(entries)));
        pending.addLast(new Pending(writes, terms.last()));
    }

    private void forced(long number) {
        if (number > writes) {
            throw new IllegalArgumentException("write " + number + " of " + writes);
        }
        long to = durable;
        while (!pending.isEmpty() && pending.peekFirst().number <= number) {
            to = pending.removeFirst().last;
        }
        if (to <= durable) {
            return;
        }
        tail.subList(0, (int) (to - durable)).clear();
        durable = to;
        if (role == Role.LEADER) {
            commit();
        } else if (leader != 0) {
            answer(0);
        }
    }

    private void drop(long index) {
        if (index > committed()) {
            throw new IllegalArgumentException("records up to " + index + " dropped, committed up to " + committed());
        }
        if (index > terms.base()) {
            terms.drop(index);
        }
    }

    private void copied(long index, long term) {
        if (!wantsCopy(index, term)) {
            throw new IllegalStateException("a copy up to " + index + " of term " + term + " was put in place of " + terms
                    + ", committed up to " + committed);
        }
        terms.copied(index, term);
        tail.clear();
        pending.clear();
        durable = index;
        committed = index;
        matched = 0;                          // the leader's next heartbeat settles it
    }

    // ---- handing over ----

    private void handOver(int to) {
        if (role != Role.LEADER || others.length == 0 || to != 0 && !peers.containsKey(to)) {
            throw new IllegalStateException("replica " + self + ", " + role + ", cannot hand over to " + to);
        }
        Peer best = to == 0 ? null : peers.get(to);
        if (best == null) {
            for (Map.Entry<Integer, Peer> e : peers.entrySet()) {
                best = best == null || e.getValue().match > best.match ? e.getValue() : best;
            }
        }
        handingTo = best.id;
        handingUntil = now + settings.electionMaxMillis();
        tellHandover();
    }

    private void tellHandover() {
        if (handingTo != 0 && peers.get(handingTo).match == terms.last()) {
            messages.add(new Message.StandNow(self, handingTo, term));
        }
    }
}
