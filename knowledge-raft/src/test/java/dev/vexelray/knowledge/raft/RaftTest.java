package dev.vexelray.knowledge.raft;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Raft's published hard cases, each by name: the figures of the paper, and those its implementations are known to have
 * got wrong. Messages are carried by hand, so each case is exactly the one named. Random ones are the testkit's
 * simulated cluster.
 */
final class RaftTest {

    static final Settings S = new Settings(100, 1_000, 2_000, 100, 4);

    /** A replica with its log in memory. */
    static final class Node implements Log {
        final int id;
        final List<Integer> members;
        final Settings settings;
        Raft raft;
        long now;
        Ballot ballot = new Ballot(0, 0);
        /** The log as written, forced or not. */
        final List<Entry> log = new ArrayList<>();
        /** Whether writes are forced as they are made. */
        boolean forces = true;
        long lastWrite;
        long committed;
        int restarts;
        final List<Output.Change> changes = new ArrayList<>();

        Node(int id, List<Integer> members, Settings settings, long... terms) {
            this.id = id;
            this.members = members;
            this.settings = settings;
            for (long t : terms) {
                log.add(new Entry(log.size() + 1, t, 0, new byte[] {(byte) t}));
            }
            restart();
        }

        void restart() {
            Terms t = new Terms(0, 0);
            log.forEach(e -> t.add(e.term()));
            raft = new Raft(id, members, settings, ballot, t, 0, this, id * 100L + restarts++, now);
            committed = 0;
        }

        @Override
        public List<Entry> read(long from, long to, int bytes) {
            int n = 0;
            int size = 0;
            while (from + n <= to && (n == 0 || size + log.get((int) from + n - 1).payload().length <= bytes)) {
                size += log.get((int) from + n++ - 1).payload().length;
            }
            return List.copyOf(log.subList((int) from - 1, (int) from - 1 + n));
        }

        List<Long> terms() {
            return log.stream().map(Entry::term).toList();
        }
    }

    /** Replicas whose messages wait in {@link #wire} until delivered. */
    static final class Net {
        final Map<Integer, Node> nodes = new TreeMap<>();
        List<Message> wire = new ArrayList<>();

        Net(int n) {
            this(n, S);
        }

        Net(int n, Settings s) {
            List<Integer> members = new ArrayList<>();
            for (int i = 1; i <= n; i++) {
                members.add(i);
            }
            members.forEach(i -> nodes.put(i, new Node(i, members, s)));
        }

        /** Replicas whose logs have records of these terms. */
        static Net of(long[]... logs) {
            Net net = new Net(logs.length);
            for (int i = 1; i <= logs.length; i++) {
                net.nodes.put(i, new Node(i, net.node(1).members, S, logs[i - 1]));
            }
            return net;
        }

        Node node(int id) {
            return nodes.get(id);
        }

        Raft raft(int id) {
            return nodes.get(id).raft;
        }

        Output step(int id, Input in) {
            Node n = node(id);
            Output o = n.raft.step(n.now, in);
            if (o.ballot() != null) {
                n.ballot = o.ballot();
            }
            wire.addAll(o.messages());
            if (o.change() != null) {
                n.changes.add(o.change());
            }
            if (o.write() != null) {
                n.log.subList((int) o.write().from() - 1, n.log.size()).clear();
                n.log.addAll(o.write().entries());
                n.lastWrite = o.write().number();
            }
            assertTrue(o.committed() >= n.committed, "committed falls");
            n.committed = o.committed();
            if (o.write() != null && n.forces) {
                step(id, new Input.Forced(n.lastWrite));
            }
            return o;
        }

        /** Delivers all that match, and what they lead to, and drops the rest. */
        void deliver(Predicate<Message> which) {
            while (!wire.isEmpty()) {
                List<Message> now = wire;
                wire = new ArrayList<>();
                now.stream().filter(which).forEach(m -> step(m.to(), new Input.Heard(m)));
            }
        }

        void among(int... ids) {
            List<Integer> in = java.util.Arrays.stream(ids).boxed().toList();
            deliver(m -> in.contains(m.from()) && in.contains(m.to()));
        }

        void deliver() {
            deliver(m -> true);
        }

        /** Time passes for all, though each notices only at its next step. */
        void pass(long millis) {
            nodes.values().forEach(n -> n.now += millis);
        }

        /** Lets {@code id} ask for votes, the other followers being just about to. */
        void timeOut(int id) {
            for (Node n : nodes.values()) {
                if (n.raft.role() != Role.LEADER) {
                    n.now = Math.max(n.now, n.raft.wakeAt() - (n.id == id ? 0 : 1));
                }
            }
            step(id, new Input.Tick());
        }

        /** {@link #timeOut}, with the messages among {@code ids} delivered. */
        void elect(int id, int... ids) {
            timeOut(id);
            among(ids);
        }

        void propose(int id, String... what) {
            step(id, new Input.Propose(java.util.Arrays.stream(what).map(w -> new Input.Item(0, w.getBytes())).toList()));
        }

        /** The leader's next heartbeat. */
        void beat(int id) {
            pass(S.heartbeatMillis());
            step(id, new Input.Tick());
        }
    }

    // ---- elections ----

    @Test
    void oneReplicaLeadsAtOnceAndNeedsNoTimer() {
        Net net = new Net(1);
        net.step(1, new Input.Tick());
        assertEquals(Role.LEADER, net.raft(1).role());
        assertEquals(new Ballot(1, 1), net.node(1).ballot);
        assertEquals(Long.MAX_VALUE, net.raft(1).wakeAt());
        net.node(1).forces = false;
        net.propose(1, "a", "b");
        assertEquals(0, net.node(1).committed, "not before it is on disk");
        net.step(1, new Input.Forced(1));
        assertEquals(2, net.node(1).committed);

        net.node(1).restart();
        net.step(1, new Input.Tick());
        assertEquals(2, net.raft(1).term());
        net.node(1).forces = true;
        net.propose(1, "c");
        assertEquals(3, net.node(1).committed, "its first record commits what it inherited");
    }

    @Test
    void aMajorityElectsAndItsLogIsCopied() {
        Net net = new Net(3);
        net.elect(2, 1, 2, 3);
        assertEquals(Role.LEADER, net.raft(2).role());
        assertEquals(2, net.raft(1).leader());
        net.propose(2, "a");
        net.deliver();
        assertEquals(1, net.node(2).committed);
        net.beat(2);
        net.deliver();
        assertEquals(1, net.node(1).committed, "followers hear of it with the next message");
        assertEquals("replica 2 is in term 1", net.node(1).changes.getFirst().why());
    }

    @Test
    void aReplicaVotesOnceATermAndRemembersItPastARestart() {
        Net net = new Net(3);
        Message.AskVote two = new Message.AskVote(2, 1, 5, false, 0, 0);
        net.step(1, new Input.Heard(two));
        assertEquals(new Ballot(5, 2), net.node(1).ballot);
        net.node(1).restart();
        net.wire.clear();
        net.step(1, new Input.Heard(new Message.AskVote(3, 1, 5, false, 9, 4)));
        net.step(1, new Input.Heard(two));
        assertEquals(List.of(new Message.Voted(1, 3, 5, false, false), new Message.Voted(1, 2, 5, false, true)),
                net.wire, "the same one may ask again");
    }

    /** §5.4.1: a vote only for a log at least as good, by last term and then by length. */
    @Test
    void aReplicaWithAWorseLogIsNotElected() {
        Net net = Net.of(new long[] {1, 1, 1}, new long[] {1, 2}, new long[] {1, 1});
        net.elect(1, 1, 2);
        assertEquals(Role.FOLLOWER, net.raft(1).role(), "longer, but its last term is earlier");
        net.elect(3, 1, 3);
        assertEquals(Role.FOLLOWER, net.raft(3).role(), "the same last term, but shorter");
        net.elect(2, 1, 2);
        assertEquals(Role.LEADER, net.raft(2).role());
    }

    @Test
    void aSplitVoteIsTriedAgain() {
        Net net = new Net(4);
        net.timeOut(1);
        net.timeOut(2);
        net.deliver(m -> !(m instanceof Message.AskVote a && !a.trial()
                && (a.from() == 1 && a.to() != 3 || a.from() == 2 && a.to() != 4)));
        assertTrue(net.nodes.values().stream().noneMatch(n -> n.raft.role() == Role.LEADER), "two votes of four each");
        long term = net.raft(1).term();
        net.elect(1, 1, 2, 3, 4);
        assertEquals(Role.LEADER, net.raft(1).role());
        assertTrue(net.raft(1).term() > term);
    }

    /** A replica cut off does not come back with a term that ends a leader's work. */
    @Test
    void aReplicaBackFromBeingCutOffDisturbsNobody() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        for (int i = 0; i < 20; i++) {
            net.pass(3_000);
            net.step(3, new Input.Tick());
            net.wire.clear();                                 // nothing of 3's arrives
            net.step(1, new Input.Heard(new Message.Appended(2, 1, 1, true, 0, 0)));
            net.beat(1);
            net.among(1, 2);
        }
        assertEquals(1, net.raft(3).term());
        net.pass(3_000);
        net.step(3, new Input.Tick());
        net.step(1, new Input.Heard(new Message.Appended(2, 1, 1, true, 0, 0)));
        net.deliver();
        assertEquals(Role.LEADER, net.raft(1).role());
        assertEquals(1, net.raft(1).term());
        assertEquals(1, net.raft(3).leader());
    }

    /** One that hears nobody, but is heard: a leader the rest still hear keeps its place. */
    @Test
    void aReplicaThatCannotHearTheLeaderIsToldNo() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        for (int i = 0; i < 100; i++) {
            net.beat(1);
            net.step(3, new Input.Tick());
            net.deliver(m -> !(m.from() == 1 && m.to() == 3));
        }
        assertEquals(Role.LEADER, net.raft(1).role());
        assertEquals(1, net.raft(1).term());
        assertEquals(0, net.raft(3).leader());
    }

    @Test
    void aLeaderCutOffStepsDown() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        for (int i = 0; i < 19; i++) {
            net.beat(1);
        }
        assertEquals(Role.LEADER, net.raft(1).role());
        net.beat(1);
        assertEquals(Role.FOLLOWER, net.raft(1).role());
        assertEquals(1, net.raft(1).term(), "in the same term: nobody else leads it");
        assertEquals("it heard from no majority for 2000 ms", net.node(1).changes.getLast().why());
        assertThrows(IllegalStateException.class, () -> net.propose(1, "x"));
    }

    // ---- replication ----

    /** Figure 7: a leader brings followers whose logs lack records, have extra ones, or both, to its own. */
    @Test
    void figure7FollowersOfEveryKindAreBroughtInLine() {
        long[] leader = {1, 1, 1, 4, 4, 5, 5, 6, 6, 6};
        long[][] followers = {{1, 1, 1, 4, 4, 5, 5, 6, 6}, {1, 1, 1, 4}, {1, 1, 1, 4, 4, 5, 5, 6, 6, 6, 6},
                {1, 1, 1, 4, 4, 5, 5, 6, 6, 6, 7, 7}, {1, 1, 1, 4, 4, 4, 4}, {1, 1, 1, 2, 2, 2, 3, 3, 3, 3, 3}};
        long[][] logs = new long[7][];
        logs[0] = leader;
        System.arraycopy(followers, 0, logs, 1, 6);
        Net net = Net.of(logs);
        net.elect(1, 1, 2, 3, 4, 5, 6, 7);
        assertEquals(7, net.raft(1).term(), "asking tells it of (d)'s term");
        net.elect(1, 1, 2, 3, 4, 5, 6, 7);
        assertEquals(Role.LEADER, net.raft(1).role(), "a, b, e and f vote for it, in term 8 as in the figure");
        assertEquals(8, net.raft(1).term());
        net.deliver();
        net.propose(1, "x");
        net.deliver();
        net.beat(1);
        net.deliver();
        for (Node n : net.nodes.values()) {
            assertEquals(net.node(1).terms(), n.terms(), "replica " + n.id);
            assertEquals(11, n.committed);
        }
    }

    /**
     * Figure 8: a record of an earlier term on a majority of disks is not committed by that: a later leader may still
     * replace it. It is, together with one of the leader's own term.
     */
    @Test
    void figure8AnEarlierTermsRecordIsNotCommittedByCounting() {
        Net net = Net.of(new long[] {1, 2}, new long[] {1, 2}, new long[] {1}, new long[] {1}, new long[] {1, 3});
        net.elect(1, 1, 2, 3, 4);                             // (c): S1 leads again, in term 4
        assertEquals(Role.LEADER, net.raft(1).role());
        net.beat(1);
        net.among(1, 2, 3);
        assertEquals(2, net.node(3).log.size(), "the record of term 2 is on three of five");
        assertEquals(0, net.node(1).committed);

        net.elect(5, 2, 3, 4, 5);                             // (d): S5 may win, and replaces it
        assertEquals(Role.LEADER, net.raft(5).role());
        net.propose(5, "y");
        net.deliver();
        net.beat(5);
        net.deliver();
        assertEquals(3, net.node(1).log.get(1).term());
        assertEquals(3, net.node(1).committed);

        Net other = Net.of(new long[] {1, 2}, new long[] {1, 2}, new long[] {1}, new long[] {1}, new long[] {1, 3});
        other.elect(1, 1, 2, 3, 4);                           // (e): with one of its own on a majority, both are
        other.propose(1, "x");
        other.among(1, 2, 3);
        assertEquals(3, other.node(1).committed);
        other.elect(5, 2, 3, 4, 5);
        assertEquals(Role.FOLLOWER, other.raft(5).role(), "and S5 cannot win");
    }

    /** An old message, shorter than what came after it, takes nothing away. */
    @Test
    void aLateAppendDoesNotCutTheLog() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.propose(1, "a");
        Message late = net.wire.stream().filter(m -> m.to() == 2).findFirst().orElseThrow();
        net.deliver();
        net.propose(1, "b", "c");
        net.deliver();
        net.step(2, new Input.Heard(late));
        assertEquals(3, net.node(2).log.size());
        assertEquals(List.of(new Message.Appended(2, 1, 1, true, 0, 3)), net.wire);
    }

    /** A follower's extra records do not count as the leader's, though its log is as long. */
    @Test
    void aHeartbeatCommitsOnlyWhatIsKnownToMatch() {
        Net net = Net.of(new long[] {1, 1}, new long[] {1, 1}, new long[] {1, 1});
        // Replica 3 has a second record of its own, and hears that the leader has committed its second.
        net.step(3, new Input.Heard(new Message.Append(1, 3, 2, 1, 1, 2, List.of())));
        assertEquals(1, net.node(3).committed);
        assertEquals(List.of(new Message.Appended(3, 1, 2, true, 1, 1)), net.wire);
    }

    /** Nothing is acknowledged, or counted by the leader itself, before it is on disk. */
    @Test
    void onlyForcedRecordsCount() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.nodes.values().forEach(n -> n.forces = false);
        net.propose(1, "a");
        net.deliver();
        assertEquals(0, net.node(1).committed);
        net.step(2, new Input.Forced(1));
        net.deliver();
        assertEquals(0, net.node(1).committed, "one of three");
        net.step(1, new Input.Forced(1));
        assertEquals(1, net.node(1).committed);

        net.propose(1, "b");
        net.deliver();
        net.step(2, new Input.Forced(2));
        net.step(3, new Input.Forced(2));
        net.deliver();
        net.beat(1);
        net.deliver();
        assertEquals(2, net.node(2).committed, "two of three have it");
        assertEquals(1, net.node(1).committed, "but not the leader, which waits for its own disk");
        net.step(1, new Input.Forced(2));
        assertEquals(2, net.node(1).committed);
    }

    /** A force that ends after its records were replaced says nothing about the new ones. */
    @Test
    void aForceOfReplacedRecordsIsNotOneOfTheNew() {
        Net net = new Net(3);
        Node two = net.node(2);
        two.forces = false;
        net.step(2, new Input.Heard(new Message.Append(1, 2, 1, 0, 0, 0,
                List.of(new Entry(1, 1, 0, new byte[1]), new Entry(2, 1, 0, new byte[1])))));
        net.step(2, new Input.Heard(new Message.Append(3, 2, 2, 1, 1, 0, List.of(new Entry(2, 2, 0, new byte[1])))));
        assertEquals(List.of(), net.wire, "nothing is on disk yet");
        net.step(2, new Input.Forced(1));
        assertEquals(List.of(new Message.Appended(2, 3, 2, true, 0, 1)), net.wire);
        net.wire.clear();
        net.step(2, new Input.Forced(2));
        assertEquals(List.of(new Message.Appended(2, 3, 2, true, 0, 2)), net.wire);
    }

    @Test
    void lostRecordsAreSentAgain() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        for (int i = 0; i < 10; i++) {
            net.propose(1, "lost " + i);
        }
        assertEquals(2 * S.window(), net.wire.size(), "no more than the window goes out unanswered");
        net.wire.clear();
        net.beat(1);
        net.deliver();
        assertEquals(10, net.node(1).committed);
        assertEquals(10, net.node(2).log.size());
    }

    @Test
    void messagesAreBoundedAndALargeRecordGoesAlone() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.wire.clear();
        net.propose(1, "x".repeat(60), "y".repeat(40), "z".repeat(500), "w");
        List<List<Long>> sent = net.wire.stream().filter(m -> m.to() == 2)
                .map(m -> ((Message.Append) m).entries().stream().map(Entry::index).toList()).toList();
        assertEquals(List.of(List.of(1L, 2L), List.of(3L), List.of(4L)), sent);
    }

    /** A leader of an old term learns that it is one, from an answer to what it goes on sending. */
    @Test
    void aReplacedLeaderIsTold() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.elect(2, 2, 3);
        assertEquals(Role.LEADER, net.raft(1).role());
        assertEquals(Role.LEADER, net.raft(2).role());
        net.step(1, new Input.Propose(List.of(new Input.Item(0, new byte[1]))));
        net.among(1, 3);
        assertEquals(Role.FOLLOWER, net.raft(1).role());
        assertEquals(2, net.raft(1).term());
        assertEquals(0, net.node(1).committed);
        net.beat(2);
        net.deliver();
        net.propose(2, "b");
        net.deliver();
        assertEquals(List.of(2L), net.node(1).terms(), "what it added alone is replaced");
    }

    // ---- copies ----

    @Test
    void aFollowerBehindTheLogTakesACopy() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        for (int i = 0; i < 6; i++) {
            net.propose(1, "r" + i);
            net.among(1, 2);
        }
        net.step(1, new Input.Dropped(5));
        assertThrows(IllegalArgumentException.class, () -> net.step(1, new Input.Dropped(7)), "not committed");
        net.beat(1);
        net.deliver();
        assertEquals(List.of(false, true), net.raft(1).followers().stream().map(Raft.Follower::needsCopy).toList());
        assertEquals(0, net.node(3).log.size());

        assertTrue(net.raft(3).wantsCopy(6, 1));
        assertFalse(net.raft(2).wantsCopy(6, 1), "it has that record");
        assertThrows(IllegalStateException.class, () -> net.step(2, new Input.Copied(6, 1)));
        net.node(3).log.addAll(net.node(1).log);              // stands for the copy's state
        net.step(3, new Input.Copied(6, 1));
        assertEquals(6, net.node(3).committed);
        net.beat(1);
        net.deliver();
        assertFalse(net.raft(1).followers().getLast().needsCopy());
        net.propose(1, "after");
        net.among(1, 3);
        assertEquals(7, net.node(1).committed);
        assertEquals(7, net.node(3).log.size());
    }

    // ---- handing over ----

    @Test
    void aLeaderHandsOverToOneThatHasEverything() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.propose(1, "a");
        net.among(1, 3);
        net.step(1, new Input.HandOver(0));
        assertFalse(net.raft(1).accepts());
        net.deliver();
        assertEquals(Role.LEADER, net.raft(3).role(), "the one furthest along, though it heard a leader just now");
        assertEquals(3, net.raft(1).leader());

        net.propose(3, "b");
        net.wire.clear();
        net.step(3, new Input.HandOver(2));
        net.deliver();
        assertEquals(Role.LEADER, net.raft(3).role(), "not while it lacks a record");
        net.beat(3);
        net.deliver();
        assertEquals(Role.LEADER, net.raft(2).role());
    }

    @Test
    void aHandOverThatFailsIsGivenUp() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.step(1, new Input.HandOver(2));
        net.wire.clear();
        for (int i = 0; i < 20; i++) {
            assertFalse(net.raft(1).accepts());
            net.beat(1);
            net.among(1, 3);
        }
        assertTrue(net.raft(1).accepts());
    }

    // ---- what must stop the host ----

    @Test
    void whatCannotBeIsAnError() {
        Net net = new Net(3);
        net.elect(1, 1, 2, 3);
        net.propose(1, "a");
        net.deliver();
        net.beat(1);
        net.deliver();
        assertThrows(IllegalStateException.class, () -> net.step(1,
                new Input.Heard(new Message.Append(2, 1, 1, 0, 0, 0, List.of()))), "two leaders of one term");
        assertThrows(IllegalStateException.class, () -> net.step(2, new Input.Heard(new Message.Append(3, 2, 9, 0, 0, 0,
                List.of(new Entry(1, 9, 0, new byte[1]))))), "a committed record replaced");
        assertThrows(IllegalArgumentException.class, () -> net.step(1,
                new Input.Heard(new Message.Voted(4, 1, 1, false, true))), "a stranger");
        assertThrows(IllegalArgumentException.class, () -> net.step(1,
                new Input.Heard(new Message.Voted(2, 3, 1, false, true))), "for another");
        assertThrows(IllegalArgumentException.class, () -> new Raft(4, List.of(1, 2, 3), S, new Ballot(0, 0),
                new Terms(0, 0), 0, net.node(1), 1, 0));
    }

    @Test
    void theSameInputsGiveTheSameOutputs() {
        List<List<Message>> runs = new ArrayList<>();
        for (int run = 0; run < 2; run++) {
            Net net = new Net(3);
            List<Message> all = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                net.pass(100);
                for (int id = 1; id <= 3; id++) {
                    net.step(id, new Input.Tick());
                    if (net.raft(id).accepts() && i % 7 == 0) {
                        net.propose(id, "p" + i);
                    }
                }
                all.addAll(net.wire);
                int cut = i / 60 % 4;
                net.deliver(m -> m.from() != cut && m.to() != cut);
            }
            assertNull(net.raft(1).followers().stream().filter(Raft.Follower::needsCopy).findAny().orElse(null));
            runs.add(all);
        }
        assertTrue(runs.getFirst().size() > 500);
        assertEquals(runs.getFirst().toString(), runs.getLast().toString());
    }
}
