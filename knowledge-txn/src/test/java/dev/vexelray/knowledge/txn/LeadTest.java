package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.time.ManualClock;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.4, on one replica: nothing is read above the lease; it is renewed as it is used, and not otherwise;
 * a restart waits for no longer than it must; and a shard can stop leading and lead again.
 */
final class LeadTest {

    static final long T0 = 1_800_000_000_000_000L;
    static final long LEASE = ReplicaSettings.DEFAULT.leaseMicros();
    static final TableDef NOTE = TableDef.builder("note").column("text", ColumnType.TEXT).notNull().build();
    static final CommitRequest.ReadItem ITEM = Bench.item(1);

    final ManualClock clock = new ManualClock(T0);
    final FaultyFileIO io = new FaultyFileIO();
    final List<String> woken = new ArrayList<>();
    final ShardSettings settings = ShardSettings.defaults().with(clock).withWait(5_000);

    Shard open() throws IOException {
        Shard s = Shard.open(io, settings, step -> {
            synchronized (woken) {
                woken.add(step);
            }
        });
        woken();
        return s;
    }

    List<String> woken() {
        synchronized (woken) {
            List<String> out = List.copyOf(woken);
            woken.clear();
            return out;
        }
    }

    static boolean step(Shard s, String name) throws IOException {
        for (Step x : s.steps()) {
            if (x.name().equals(name)) {
                return x.step();
            }
        }
        throw new AssertionError(name);
    }

    static void stepAll(Shard s) throws IOException {
        for (Step x : s.steps()) {
            x.step();
        }
    }

    /** {@code call} on another thread, with every step called until it answers. */
    static <T> T run(Shard s, java.util.function.Supplier<T> call) throws IOException {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(call);
        while (!f.isDone()) {
            stepAll(s);
        }
        return f.join();
    }

    static Id insert(Shard s, String text) throws IOException {
        return run(s, () -> {
            try (Txn t = s.begin(TxnOptions.snapshot())) {
                Id id = t.insert("note", Row.of(text));
                assertTrue(t.commit(CommitOptions.none()).committed());
                return id;
            }
        });
    }

    /**
     * While a batch is being applied, the newest commit is in the store and reads at it are not let through yet. The
     * shard's own watermark must not say more than that: a micro-commit validated at it would be refused.
     */
    @Test
    void whatIsToldAsAppliedIsNeverAboveWhatMayBeRead() throws IOException {
        try (Shard s = open()) {
            assertTrue(run(s, () -> s.ddl(Ddl.createTable(NOTE))).committed());
            Sequencer q = s.leader().sequencer;
            List<Timestamp> told = new ArrayList<>();
            q.applied((records, positions) -> {
                s.applied(records, positions);
                Timestamp at = s.watermark();
                told.add(at);
                assertFalse(at.isAfter(q.appliedWatermark()), at + " is above " + q.appliedWatermark());
                s.beginApplied(at).close();
            });
            for (int i = 0; i < 5; i++) {
                insert(s, "t" + i);
            }
            assertTrue(told.size() >= 5);
            assertFalse(s.watermark().isBefore(s.leader().sequencer.settledTo()), "and it is no lower afterwards");
        }
    }

    @Test
    void aReadAboveTheLeaseWaitsForItsRenewal() throws IOException {
        try (Shard s = open()) {
            Sequencer q = s.leader().sequencer;
            Timestamp end = q.lease();
            assertEquals(end, s.store.lease(), "the first lease is in the log before anything is served");
            clock.advance(2 * LEASE);
            Timestamp now = s.hlc.now();
            assertFalse(q.tryServe(ITEM, now));
            assertEquals(List.of(Step.SEQUENCER), woken(), "it asks, once");
            assertFalse(q.canRead(now));
            assertEquals(List.of(), woken());
            assertTrue(q.tryServe(ITEM, end), "at the lease's end it may still be read");
            assertEquals(end, s.leader().sequencer.closed(), "nothing above it is promised");
            assertTrue(step(s, Step.SEQUENCER));
            assertTrue(q.tryServe(ITEM, now));
            assertFalse(q.lease().isBefore(now.plusMicros(LEASE)));
            assertEquals(q.lease(), s.store.lease());
        }
    }

    /** Whoever still waits when the shard closes is answered then, not once it has waited for 30 s (slice 7 W5). */
    @Test
    void closingAnswersWhatIsStillQueued() throws Exception {
        Shard s = open();
        Sequencer q = s.leader().sequencer;
        var queued = q.release(77);
        assertFalse(queued.isDone(), "nobody steps it");
        s.close();
        var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                () -> queued.get(0, java.util.concurrent.TimeUnit.MILLISECONDS));
        assertTrue(e.getCause() instanceof dev.vexelray.knowledge.api.NotLeader n && !n.inDoubt(), e.toString());
        assertTrue(q.release(78).isCompletedExceptionally(), "and so is whoever comes after");
    }

    @Test
    void halfUsedItIsRenewedBeforeAnyoneWaits() throws IOException {
        try (Shard s = open()) {
            Sequencer q = s.leader().sequencer;
            Timestamp end = q.lease();
            clock.advance(LEASE / 2 - 1_000);
            assertTrue(q.tryServe(ITEM, s.hlc.now()));
            assertEquals(List.of(), woken(), "less than half is used");
            assertFalse(step(s, Step.SEQUENCER));
            clock.advance(2_000);
            assertTrue(q.tryServe(ITEM, s.hlc.now()), "served, and a renewal asked for");
            assertEquals(List.of(Step.SEQUENCER), woken());
            assertTrue(step(s, Step.SEQUENCER));
            assertTrue(q.lease().isAfter(end));
            woken();
            assertTrue(q.tryServe(ITEM, s.hlc.now()));
            assertEquals(List.of(), woken());
            assertFalse(step(s, Step.SEQUENCER), "and then nothing is left to do");
        }
    }

    @Test
    void aShardNobodyReadsRenewsNothing() throws IOException {
        try (Shard s = open()) {
            long last = s.replica.last();
            clock.advance(LEASE * 2 / 3);
            assertFalse(step(s, Step.SEQUENCER), "past half the lease, but nobody asked; and no IDs are due yet");
            for (int i = 0; i < 100; i++) {
                clock.advance(LEASE);
                step(s, Step.COMPACTOR);            // as on the daemons: it has a timer, the sequencer only wakes
                assertEquals(List.of(), woken());
            }
            assertEquals(last, s.replica.last());
        }
    }

    static FaultyFileIO.Survival survival(Random r) {
        return new FaultyFileIO.Survival() {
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
        };
    }

    /** What the lease is for: whoever finds the log after a crash finds a lease at or above every read served. */
    @Test
    void theLogHoldsALeaseForEveryReadServed() throws IOException {
        int crashes = 0;
        for (long seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            ManualClock clock = new ManualClock(T0);
            FaultyFileIO io = new FaultyFileIO();
            ShardSettings settings = ShardSettings.defaults().with(clock);
            Timestamp read = Timestamp.ZERO;
            for (int life = 0; life < 6; life++) {
                Shard s;
                io.crashAfter(1 + r.nextInt(60));
                try {
                    s = Shard.open(io, settings);
                } catch (IOException e) {
                    assertTrue(io.crashed());
                    io.restart(survival(r));
                    crashes++;
                    continue;
                }
                assertTrue(s.hlc.current().isAfter(read), "seed " + seed + ": its clock starts above every read");
                Sequencer q = s.leader().sequencer;
                try {
                    for (int i = 0; i < 60; i++) {
                        switch (r.nextInt(4)) {
                            case 0 -> clock.advance(r.nextInt(2_000_000));
                            case 1 -> q.submit(new CommitRequest(s.nextTxnId(), null, s.hlc.now(), s.hlc.current(),
                                    false, false, List.of(new dev.vexelray.knowledge.storage.log.CommitRecord.Write(
                                            Bench.OBJECT, Bench.key(r.nextInt(5)), new byte[1])),
                                    List.of(), List.of(), List.of()));
                            case 2 -> q.step();
                            default -> {
                                Timestamp at = s.hlc.now();
                                if (q.tryServe(Bench.item(r.nextInt(5)), at)) {
                                    read = at;
                                    assertFalse(s.store.lease().isBefore(at), "seed " + seed + ": a read at " + at
                                            + " under a lease to " + s.store.lease());
                                }
                            }
                        }
                    }
                } catch (IOException e) {
                    assertTrue(io.crashed(), e::toString);
                    crashes++;
                }
                io.restart(survival(r));
            }
        }
        assertTrue(crashes > 300, "crashes: " + crashes);
    }

    @Test
    void aRestartWaitsForNoLongerThanItMust() throws IOException {
        open().close();
        long before = clock.nowMicros();
        open().close();
        assertEquals(before + settings.maxOffsetMicros() + 1, clock.nowMicros(), "straight away: max_offset, as ever");
        clock.advance(LEASE - 100_000);
        before = clock.nowMicros();
        open().close();
        assertTrue(clock.nowMicros() > before && clock.nowMicros() <= before + 100_002,
                "near the lease's end: until then, " + (clock.nowMicros() - before));
        clock.advance(LEASE + 1_000);
        before = clock.nowMicros();
        open().close();
        assertEquals(before, clock.nowMicros(), "after it: not at all");
    }

    @Test
    void itStopsLeadingAndLeadsAgain() throws IOException {
        try (Shard s = open()) {
            assertTrue(run(s, () -> s.ddl(Ddl.createTable(NOTE))).committed());
            Id first = insert(s, "first");

            Txn open = s.begin(TxnOptions.snapshot());
            open.insert("note", Row.of("never committed"));
            Txn late = s.begin(TxnOptions.snapshot());
            late.insert("note", Row.of("queued"));
            CompletableFuture<Outcome> queued = late.commitAsync(CommitOptions.none());
            Txn priority = s.begin(TxnOptions.snapshot().withPriority());
            Timestamp watermark = s.watermark();

            s.follow("replica 2 leads");
            assertFalse(assertInstanceOf(NotLeader.class, assertThrows(CompletionException.class, queued::join)
                    .getCause()).inDoubt(), "it was never sent");
            assertThrows(NotLeader.class, () -> open.get("note", first));
            assertThrows(NotLeader.class, () -> open.commit(CommitOptions.none()));
            assertThrows(NotLeader.class, () -> priority.get("note", first));
            assertThrows(NotLeader.class, () -> s.begin(TxnOptions.snapshot()));
            assertThrows(NotLeader.class, () -> s.ddl(Ddl.dropTable("note")));
            open.close();
            priority.close();
            late.close();
            assertEquals(0, s.openTransactions(), "no snapshot is held");
            for (Step x : s.steps()) {
                x.step();                               // what every replica has still runs
            }
            assertFalse(step(s, Step.SEQUENCER));
            assertFalse(s.watermark().isBefore(watermark));

            clock.advance(2 * LEASE);
            s.lead(s.replica.again(), s.store.lease());
            Id second = insert(s, "second");
            assertTrue(second.compareTo(first) > 0);
            List<String> found = run(s, () -> {
                try (Txn t = s.begin(TxnOptions.snapshot())) {
                    return List.of((String) t.get("note", first).orElseThrow().get(0),
                            (String) t.get("note", second).orElseThrow().get(0));
                }
            });
            assertEquals(List.of("first", "second"), found);
        }
    }

    @Test
    void theNextLeaderFinishesABuild() throws IOException {
        try (Shard s = open()) {
            assertTrue(run(s, () -> s.ddl(Ddl.createTable(NOTE))).committed());
            for (int i = 0; i < 3 * IndexBuilder.BATCH; i += 100) {
                run(s, () -> {
                    try (Txn t = s.begin(TxnOptions.snapshot())) {
                        for (int k = 0; k < 100; k++) {
                            t.insert("note", Row.of("note " + k));
                        }
                        return t.commit(CommitOptions.none());
                    }
                });
            }
            CompletableFuture<Outcome> ddl = CompletableFuture.supplyAsync(() ->
                    s.ddl(Ddl.addIndex("note", new IndexDef("note_text", List.of("text"), false))));
            while (s.openTransactions() == 0) {         // the build's snapshot, once it has begun
                step(s, Step.SEQUENCER);
                step(s, Step.BUILDER);
            }
            step(s, Step.SEQUENCER);                    // its first batch, with its progress
            s.follow("replica 2 leads");
            assertTrue(assertInstanceOf(NotLeader.class, assertThrows(CompletionException.class, ddl::join).getCause())
                    .inDoubt(), "the build goes on");
            assertEquals(0, s.openTransactions());
            clock.advance(2 * LEASE);
            s.lead(s.replica.again(), s.store.lease());
            for (int i = 0; i < 100; i++) {
                stepAll(s);
            }
            assertEquals(List.of(), run(s, () -> s.catalogTable("note").orElseThrow().building()));
            assertEquals(0, s.openTransactions());
        }
    }
}
