package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.store.VersionStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.4 and N-17: the sequencer goes on while the batches it sent wait to be committed. A replica here
 * forces its log at once and calls it committed only when told, as one waiting for the others would.
 */
final class BatchesOutTest {

    /** Commits only up to where it is let. */
    static final class Held implements Lead {
        final Lead lead;
        long upTo;
        String over;

        Held(VersionStore store) throws IOException {
            lead = Shard.alone(store);
        }

        @Override
        public int self() {
            return lead.self();
        }

        @Override
        public List<LogPosition> append(List<Record> records) throws IOException {
            if (over != null) {
                throw new NotLeader(over, false);
            }
            return lead.append(records);
        }

        @Override
        public long last() {
            return lead.last();
        }

        @Override
        public long committed() {
            return Math.min(upTo, lead.committed());
        }
    }

    record Node(VersionStore store, Held held, NatClock clock, Sequencer sequencer) implements AutoCloseable {

        static Node open(SequencerConfig config) throws IOException {
            VersionStore store = VersionStore.open(new FaultyFileIO(), Bench.STORE);
            Held held = new Held(store);
            NatClock clock = new NatClock(0);
            return new Node(store, held, clock, Sequencer.unleased(store, held, clock, config, Timestamp.ZERO,
                    Sequencer::describeRaw));
        }

        static Node open() throws IOException {
            return open(SequencerConfig.DEFAULT);
        }

        /** Submits a commit in a batch of its own. */
        CompletableFuture<Outcome> send(CommitRequest c) throws IOException {
            CompletableFuture<Outcome> f = sequencer.submit(c);
            sequencer.step();
            return f;
        }

        /** Commits the oldest {@code n} batches of one record each. */
        void commit(int n) throws IOException {
            held.upTo += n;
            sequencer.step();
        }

        @Override
        public void close() throws IOException {
            store.close();
        }
    }

    static CommitRequest write(long id, long idem, long snapshot, long... keys) {
        return Bench.commit(id, idem, snapshot, 0, false, false, keys);
    }

    static long ts(CompletableFuture<Outcome> f) {
        return assertInstanceOf(Outcome.Committed.class, f.join()).commitTs().wallMicros();
    }

    @Test
    void aBatchIsReadAndAnsweredOnlyOnceCommitted() throws IOException {
        try (Node n = Node.open()) {
            CompletableFuture<Outcome> a = n.send(write(1, 1, 0, 10));
            CompletableFuture<Outcome> b = n.send(write(2, 2, 0, 20));
            assertEquals(2, n.sequencer.batchesOut());
            assertFalse(a.isDone() || b.isDone(), "neither is committed");
            Timestamp now = n.clock.current();
            assertFalse(n.sequencer.tryServe(Bench.item(10), now), "what it writes is not read");
            assertTrue(n.sequencer.tryServe(Bench.item(30), now), "anything else is");
            assertFalse(n.sequencer.canRead(now));

            n.commit(1);
            long first = ts(a);
            assertFalse(b.isDone());
            assertEquals(1, n.sequencer.batchesOut());
            assertTrue(n.sequencer.tryServe(Bench.item(10), now));
            assertFalse(n.sequencer.tryServe(Bench.item(20), now));
            assertFalse(n.sequencer.appliedWatermark().isBefore(NatClock.ts(first)), "it moved past the first");

            n.commit(1);
            assertTrue(ts(b) > first);
            assertTrue(n.sequencer.canRead(now));
        }
    }

    @Test
    void aConflictIsSeenWithABatchStillOut() throws IOException {
        try (Node n = Node.open()) {
            n.send(write(1, 1, 0, 10));
            CompletableFuture<Outcome> b = n.send(write(2, 2, 0, 20));
            n.commit(1);
            CompletableFuture<Outcome> c = n.send(write(3, 3, 0, 20));
            n.held.upTo = Long.MAX_VALUE;
            n.sequencer.step();
            assertEquals(NatClock.ts(ts(b)), assertInstanceOf(Outcome.Conflict.class, c.join()).winner(),
                    "the second is remembered once the first is settled");
        }
    }

    @Test
    void aLeaseCountsOnlyOnceCommitted() throws IOException {
        try (VersionStore store = VersionStore.open(new FaultyFileIO(), Bench.STORE)) {
            Held held = new Held(store);
            Sequencer s = Sequencer.open(store, held, ReplicaSettings.DEFAULT, new NatClock(5), SequencerConfig.DEFAULT,
                    Timestamp.ZERO, Sequencer::describeRaw);
            s.step();
            assertEquals(1, s.batchesOut(), "the first lease is out");
            assertFalse(s.canRead(NatClock.ts(5)), "a later leader might not find it");
            assertEquals(Timestamp.ZERO, store.lease());
            held.upTo = 1;
            s.step();
            assertTrue(s.canRead(NatClock.ts(5)));
            assertEquals(s.lease(), store.lease());
        }
    }

    @Test
    void aRefusalWaitsForWhatItWasRefusedFor() throws IOException {
        try (Node n = Node.open()) {
            CompletableFuture<Outcome> a = n.send(write(1, 1, 0, 10));
            CompletableFuture<Outcome> conflict = n.send(write(2, 2, 0, 10));
            CompletableFuture<Outcome> again = n.send(write(3, 1, 0, 10));
            assertFalse(conflict.isDone(), "it would say that the first was committed");
            assertFalse(again.isDone(), "and so would this");
            n.commit(1);
            long first = ts(a);
            n.held.upTo = Long.MAX_VALUE;
            n.sequencer.step();
            assertEquals(NatClock.ts(first), assertInstanceOf(Outcome.Conflict.class, conflict.join()).winner());
            assertEquals(new Outcome.Duplicate(new Outcome.Committed(NatClock.ts(first))), again.join());
        }
    }

    @Test
    void noMoreThanEightAreOut() throws IOException {
        try (Node n = Node.open()) {
            List<CompletableFuture<Outcome>> answers = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                answers.add(n.send(write(i + 1, i + 1, 0, 100 + i)));
            }
            assertEquals(8, n.sequencer.batchesOut());
            assertFalse(n.sequencer.step(), "nothing to do until one is committed");
            n.held.upTo = Long.MAX_VALUE;
            while (n.sequencer.step()) {
                // the four that waited go as one batch
            }
            long last = 0;
            for (CompletableFuture<Outcome> a : answers) {
                assertTrue(ts(a) > last, "in the order they were sent");
                last = ts(a);
            }
        }
    }

    @Test
    void rowsThatRideAreToldApart() throws IOException {
        try (Node n = Node.open()) {
            List<Integer> applied = new ArrayList<>();
            int[] rows = {0};
            n.sequencer.systemWriter(new Sequencer.SystemWriter() {
                @Override
                public boolean wants() {
                    return rows[0] < 3;
                }

                @Override
                public Sequencer.Riding take() {
                    int k = rows[0]++;
                    return new Sequencer.Riding(List.of(new CommitRecord.Write(Bench.OBJECT, Bench.key(k),
                            Bench.key(k))), () -> applied.add(k));
                }
            });
            for (int i = 0; i < 3; i++) {
                n.sequencer.step();
            }
            n.commit(2);
            assertEquals(List.of(0, 1), applied);
            n.commit(1);
            assertEquals(List.of(0, 1, 2), applied);
        }
    }

    @Test
    void stoppingRefusesWhatWasQueuedAndDoubtsWhatWasOut() throws IOException {
        try (Node n = Node.open()) {
            CompletableFuture<Outcome> out = n.send(write(1, 1, 0, 10));
            CompletableFuture<Outcome> queued = n.sequencer.submit(write(2, 2, 0, 20));
            Timestamp before = n.sequencer.appliedWatermark();
            n.sequencer.stop("replica 2 leads");
            assertTrue(refused(out).inDoubt());
            assertFalse(refused(queued).inDoubt());
            assertFalse(refused(n.sequencer.submit(write(3, 3, 0, 30))).inDoubt());
            assertFalse(n.sequencer.step());
            assertFalse(n.sequencer.canRead(before), "it leads no more, so it reads nothing");
            assertThrows(NotLeader.class, () -> n.sequencer.awaitApplied(before, 1, TimeUnit.HOURS));
            assertEquals(before, n.sequencer.appliedWatermark(), "still below what is in doubt");
        }
    }

    @Test
    void aLeadLostBeforeABatchIsSentRefusesItWithoutDoubt() throws IOException {
        try (Node n = Node.open()) {
            CompletableFuture<Outcome> out = n.send(write(1, 1, 0, 10));
            n.held.over = "replica 2 leads";
            CompletableFuture<Outcome> next = n.send(write(2, 2, 0, 20));
            assertFalse(refused(next).inDoubt(), "it never left this replica");
            assertTrue(refused(out).inDoubt());
            assertFalse(refused(n.sequencer.submit(write(3, 3, 0, 30))).inDoubt());
        }
    }

    static NotLeader refused(CompletableFuture<?> f) {
        return assertInstanceOf(NotLeader.class, assertThrows(CompletionException.class, f::join).getCause());
    }

    /**
     * Deciding against commits in flight is deciding against commits applied: random histories, one node committing at
     * once and one whenever it pleases, come to the same outcomes and the same rows.
     */
    @Test
    void whenBatchesAreCommittedChangesNoOutcome() throws IOException {
        int[] seen = new int[4];
        for (long seed = 0; seed < 400; seed++) {
            Random r = new Random(seed);
            SequencerConfig config = new SequencerConfig(60, 200, 5, 3, 1000);
            try (Node late = Node.open(config); Node prompt = Node.open(config)) {
                prompt.held.upTo = Long.MAX_VALUE;
                List<CompletableFuture<Outcome>> a = new ArrayList<>();
                List<CompletableFuture<Outcome>> b = new ArrayList<>();
                for (int i = 0; i < 60; i++) {
                    for (int k = r.nextInt(4); k > 0; k--) {
                        long now = late.clock.current().wallMicros();
                        CommitRequest c = Bench.commit(a.size() + 1, 1 + r.nextInt(40),
                                Math.max(0, now - r.nextInt(12)), now, false, r.nextInt(8) == 0,
                                r.nextBoolean() ? List.of() : List.of(new long[] {r.nextInt(6), 6 + r.nextInt(4)}),
                                r.nextInt(12), 12 + r.nextInt(12));
                        a.add(late.sequencer.submit(c));
                        b.add(prompt.sequencer.submit(c));
                    }
                    if (late.sequencer.batchesOut() == 8) {
                        late.held.upTo = Long.MAX_VALUE;        // or it would decide later than the other
                        late.sequencer.step();
                    } else {
                        // Anywhere between: some of the batches out, all or none.
                        long done = late.held.committed();
                        late.held.upTo = done + r.nextInt((int) (late.held.last() - done) + 1);
                        late.sequencer.step();
                    }
                    prompt.sequencer.step();
                    seen[0] = Math.max(seen[0], late.sequencer.batchesOut());
                }
                late.held.upTo = Long.MAX_VALUE;
                while (late.sequencer.step() | prompt.sequencer.step()) {
                    // the rest
                }
                for (int i = 0; i < a.size(); i++) {
                    Outcome o = a.get(i).join();
                    assertEquals(b.get(i).join(), o, "seed " + seed + ", commit " + (i + 1));
                    seen[o instanceof Outcome.Committed ? 1 : o instanceof Outcome.Conflict ? 2 : 3]++;
                }
                assertEquals(rows(prompt), rows(late), "seed " + seed);
            }
        }
        assertTrue(seen[0] >= 6 && seen[1] > 1000 && seen[2] > 1000 && seen[3] > 100,
                "batches out, committed, conflicts, others: " + java.util.Arrays.toString(seen));
    }

    static Map<Long, Long> rows(Node n) throws IOException {
        Map<Long, Long> out = new TreeMap<>();
        try (VersionStore.Cursor c = n.store.scan(Bench.OBJECT, new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                out.put(Bench.key(c.key()), c.ts().wallMicros());
            }
        }
        return out;
    }
}
