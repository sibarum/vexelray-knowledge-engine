package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.vexelray.knowledge.txn.Bench.commit;
import static dev.vexelray.knowledge.txn.Bench.committed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 1 plan §8.1, the sequencer: each ranking tier decides a batch as specified; committed always wins; deadline
 * refusal; idempotent retry returns the original outcome, including after a restart; trusted timestamps; and the Lean
 * findings as regression tests. All on the model's clock ({@link NatClock}), with X = 10 and W = 600 as in
 * {@code proofs/KnowledgeProofs/Counterexamples.lean}.
 */
final class SequencerTest {

    static final long X = 10;
    static final long W = 600;

    static Bench bench() throws IOException {
        return new Bench(X, W, Long.MAX_VALUE);
    }

    /** Two commits on one key in one batch: the first ranked commits, the other conflicts with it. */
    static void firstWins(CommitRequest winner, CommitRequest loser) throws IOException {
        try (Bench b = bench()) {
            b.clock.advance(5);
            Map<Long, Outcome> o = b.step(loser, winner);
            assertTrue(o.get(winner.txnId()).committed(), "winner: " + o);
            Outcome.Conflict c = assertInstanceOf(Outcome.Conflict.class, o.get(loser.txnId()), "loser: " + o);
            assertEquals(((Outcome.Committed) o.get(winner.txnId())).commitTs(), c.winner());
        }
    }

    @Test
    void tier1APriorityHolderBeatsANewerSnapshot() throws IOException {
        firstWins(commit(2, 2, 1, 5, false, true, 7), commit(1, 1, 4, 5, false, false, 7));
    }

    @Test
    void tier2TheNewerSnapshotWins() throws IOException {
        firstWins(commit(2, 2, 4, 5, false, false, 7), commit(1, 1, 3, 1, true, false, 7));
    }

    @Test
    void tier3TheEarlierStampWins() throws IOException {
        firstWins(commit(2, 2, 4, 2, false, false, 7), commit(1, 1, 4, 3, true, false, 7));
    }

    @Test
    void tier4ATrustedClientBeatsAnUntrustedOne() throws IOException {
        firstWins(commit(2, 2, 4, 3, true, false, 7), commit(1, 1, 4, 3, false, false, 7));
    }

    @Test
    void tier5TheLowerIdWins() throws IOException {
        firstWins(commit(1, 1, 4, 3, false, false, 7), commit(2, 2, 4, 3, false, false, 7));
    }

    @Test
    void aCommittedVersionAlwaysWins() throws IOException {
        try (Bench b = bench()) {
            assertEquals(committed(1), b.step(commit(1, 1, 0, 0, false, false, 7)).get(1L));
            Outcome o = b.step(commit(2, 2, 0, 0, true, true, 7)).get(2L);
            assertInstanceOf(Outcome.Conflict.class, o, "priority, trust and an early stamp do not revoke a commit");
            assertTrue(b.step(commit(3, 3, 1, 1, false, false, 7)).get(3L).committed(), "a snapshot after it may");
        }
    }

    @Test
    void aCommitAtItsDeadlineIsRefused() throws IOException {
        try (Bench b = bench()) {
            b.clock.advance(X + 3);
            assertInstanceOf(Outcome.DeadlineExceeded.class, b.step(commit(1, 1, 3, 3, false, false, 7)).get(1L));
            assertTrue(b.step(commit(2, 2, 4, 4, false, false, 7)).get(2L).committed(), "one tick inside it");
        }
    }

    @Test
    void aRetryGetsTheOriginalOutcomeWithinTheWindowAndAfterARestart() throws IOException {
        try (Bench b = bench()) {
            Outcome first = b.step(commit(1, 42, 0, 0, false, false, 7)).get(1L);
            assertEquals(committed(1), first);
            assertEquals(new Outcome.Duplicate(first), b.step(commit(9, 42, 0, 0, false, false, 7)).get(9L));
            assertEquals(Map.of(7L, 1L), b.visible(7, 7, 100), "and nothing was written twice");

            Map<Long, Outcome> inOne = b.step(commit(3, 43, 1, 1, false, false, 8), commit(4, 43, 1, 1, false, false, 8));
            assertTrue(inOne.get(3L).committed());
            assertEquals(new Outcome.Duplicate(inOne.get(3L)), inOne.get(4L), "a duplicate in the same batch");

            Outcome conflict = b.step(commit(5, 44, 0, 0, false, false, 7)).get(5L);
            assertInstanceOf(Outcome.Conflict.class, conflict);

            b.restart();
            assertEquals(new Outcome.Duplicate(first), b.step(commit(10, 42, 0, 0, false, false, 7)).get(10L));
            assertEquals(new Outcome.Duplicate(conflict), b.step(commit(11, 44, 5, 5, false, false, 9)).get(11L),
                    "a refusal is remembered too");

            b.clock.advance(W + 1);
            assertTrue(b.step(commit(12, 42, b.clock.value(), b.clock.value(), false, false, 7)).get(12L).committed(),
                    "past the window the key is decided afresh");
        }
    }

    /** Slice 7 plan N-9: keys past their window are deleted, beside other work, a few at a time and oldest first. */
    @Test
    void expiredKeysAreDeleted() throws IOException {
        try (Bench b = bench()) {
            for (int i = 0; i < 100; i++) {
                long now = b.clock.value();
                assertTrue(b.step(commit(i + 1, 1000 + i, now, now, false, false, 7)).get(i + 1L).committed());
            }
            long conflicts = b.clock.value();
            b.step(commit(200, 2000, 0, conflicts, false, false, 7));            // a refusal's key too
            assertEquals(101, b.sequencer.remembered());
            assertEquals(101, idempotencyRows(b));

            b.clock.advance(W);                                                  // all but the last few decided
            b.sequencer.step();
            assertEquals(101, idempotencyRows(b), "an idle sequencer writes nothing for this");
            b.clock.advance(1);

            int left = 101;
            for (int i = 0; left > 1; i++) {
                assertTrue(i < 10, "still " + left);
                long now = b.clock.value();
                assertTrue(b.step(commit(300 + i, 3000 + i, now, now, false, false, 7)).get(300L + i).committed());
                left = Math.max(0, left - 2 - Sequencer.EXPIRED_AT_LEAST);
                assertEquals(left + i + 1, b.sequencer.remembered());
                assertEquals(left + i + 1, idempotencyRows(b));
            }

            // A key decided again after its deletion is remembered again, past a restart.
            long now = b.clock.value();
            Outcome again = b.step(commit(400, 1000, now, now, false, false, 7)).get(400L);
            assertTrue(again.committed());
            int rows = idempotencyRows(b);
            b.restart();
            assertEquals(rows, b.sequencer.remembered(), "opening reads no deleted key");
            assertEquals(new Outcome.Duplicate(again), b.step(commit(401, 1000, now, now, false, false, 7)).get(401L));
        }
    }

    /** A key expired and decided again in one batch keeps its new row; keys as large as a record are deleted too. */
    @Test
    void anExpiredKeyDecidedAgainIsKeptAndLargeKeysAreDeletedInTurn() throws IOException {
        try (Bench b = bench()) {
            b.step(commit(1, 1, 0, 0, false, false, 7));
            b.clock.advance(W + 5);
            long now = b.clock.value();
            Outcome again = b.step(commit(2, 1, now, now, false, false, 7)).get(2L);
            assertTrue(again.committed());
            b.restart();
            assertEquals(new Outcome.Duplicate(again), b.step(commit(3, 1, now, now, false, false, 7)).get(3L));

            for (int i = 0; i < 20; i++) {
                byte[] key = new byte[20 << 10];
                key[0] = (byte) i;
                b.sequencer.prepare(List.of(new CommitRequest(100 + i, key, b.clock.current(), b.clock.current(),
                        false, false, List.of(new CommitRecord.Write(Bench.OBJECT, Bench.key(8), new byte[0])),
                        List.of(), List.of(), List.of())));
                b.sequencer.publish();
            }
            assertEquals(21, b.sequencer.remembered());
            b.clock.advance(W + 1);
            for (int i = 0; i < 20; i++) {
                now = b.clock.value();
                assertTrue(b.step(commit(200 + i, 200 + i, now, now, false, false, 7)).get(200L + i).committed());
            }
            assertEquals(20, b.sequencer.remembered(), "one large key each time, and the small one with the first");
            assertEquals(20, idempotencyRows(b));
        }
    }

    private static int idempotencyRows(Bench b) throws IOException {
        int n = 0;
        try (var c = b.store.scan(SystemObjects.IDEMPOTENCY, new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    @Test
    void aTrustedStampAboveTheClockIsHonouredAndOneBelowIsAFloor() throws IOException {
        try (Bench b = bench()) {
            b.clock.advance(10);
            assertEquals(committed(15), b.step(commit(1, 1, 10, 15, true, false, 1)).get(1L));
            assertEquals(committed(16), b.step(commit(2, 2, 15, 3, true, false, 2)).get(2L));
        }
    }

    @Test
    void aWriteIsStampedAboveAReadAlreadyServed() throws Exception {
        try (Bench b = bench()) {
            b.sequencer.serve(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(7)), NatClock.ts(20), 1, TimeUnit.SECONDS);
            Outcome o = b.step(commit(1, 1, 15, 15, false, false, 7)).get(1L);
            assertTrue(((Outcome.Committed) o).commitTs().isAfter(NatClock.ts(20)), o.toString());
        }
    }

    // ---- the Lean findings, as regressions ----

    /**
     * {@code clock_wait_not_enough}: a read at a timestamp stamped but not yet forced waits for the force, instead of
     * reading nothing and then seeing the version appear beneath it.
     */
    @Test
    void aReadWaitsForABatchInFlightNotOnlyTheClock() throws Exception {
        try (Bench b = bench()) {
            assertEquals(committed(1), b.sequencer.prepare(List.of(commit(0, 0, 0, 0, false, false, 0)))
                    .getFirst().outcome());
            assertTrue(b.clock.current().compareTo(NatClock.ts(1)) >= 0, "the clock is past the read");
            assertFalse(b.sequencer.canRead(NatClock.ts(1)), "but the batch is in flight");
            assertTrue(b.sequencer.canRead(NatClock.ts(0)));

            AtomicReference<Map<Long, Long>> seen = new AtomicReference<>();
            CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> {
                try {
                    b.sequencer.serve(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(0)), NatClock.ts(1), 10,
                            TimeUnit.SECONDS);
                    seen.set(b.visible(0, 0, 1));
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Thread.sleep(50);
            assertFalse(reader.isDone(), "the read is waiting");
            b.sequencer.publish();
            reader.get(10, TimeUnit.SECONDS);
            assertEquals(Map.of(0L, 1L), seen.get(), "and sees the version once it is applied");
        }
    }

    /**
     * {@code served_is_for_its_item}: a read waits only for the commits in flight that write what it covers. One of
     * another key, or a range beside it, is served during the force; one that covers it is not, and neither is a wait
     * for the watermark.
     */
    @Test
    void aReadWaitsOnlyForTheCommitsThatWriteWhatItCovers() throws Exception {
        try (Bench b = bench()) {
            assertEquals(committed(1), b.sequencer.prepare(List.of(commit(0, 0, 0, 0, false, false, 5)))
                    .getFirst().outcome());
            Timestamp at = NatClock.ts(1);
            assertFalse(b.sequencer.canRead(at), "the batch is in flight");
            assertTrue(b.sequencer.tryServe(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(4)), at));
            assertTrue(b.sequencer.tryServe(new CommitRequest.RangeRead(Bench.OBJECT, Bench.key(1), Bench.key(5)), at),
                    "up to the key, not including it");
            assertTrue(b.sequencer.tryServe(new CommitRequest.RangeRead(Bench.OBJECT, Bench.key(6), null), at));
            assertTrue(b.sequencer.tryServe(new CommitRequest.RangeRead(Bench.OBJECT + 1, new byte[0], null), at),
                    "another object");
            assertFalse(b.sequencer.tryServe(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(5)), at));
            assertFalse(b.sequencer.tryServe(new CommitRequest.RangeRead(Bench.OBJECT, Bench.key(5), Bench.key(6)), at));
            assertFalse(b.sequencer.tryServe(new CommitRequest.RangeRead(Bench.OBJECT, new byte[0], null), at));
            assertTrue(b.sequencer.tryServe(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(5)), NatClock.ts(0)),
                    "below its timestamp");
            assertThrows(java.util.concurrent.TimeoutException.class,
                    () -> b.sequencer.awaitApplied(at, 1, TimeUnit.MILLISECONDS));
            b.sequencer.publish();
            b.sequencer.awaitApplied(at, 1, TimeUnit.MILLISECONDS);
            assertTrue(b.sequencer.tryServe(new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(5)), at));
            assertEquals(Map.of(5L, 1L), b.visible(0, 9, 1));
        }
    }

    /**
     * {@code honour_past_hides_write}: a trusted stamp below the clock never puts a version beneath an earlier one,
     * so an acknowledged write is never hidden.
     */
    @Test
    void aTrustedStampInThePastCannotHideAWrite() throws IOException {
        try (Bench b = bench()) {
            b.clock.advance(10);
            assertEquals(committed(11), b.step(commit(1, 1, 10, 10, false, false, 0)).get(1L));
            Outcome t = b.step(commit(2, 2, 11, 5, true, false, 0)).get(2L);
            assertEquals(committed(12), t, "above the clock, not at 5");
            assertEquals(Map.of(0L, 12L), b.visible(0, 0, 100), "t's write is the one readers see");
        }
    }

    /**
     * {@code clamped_advantage}: for ranking, a trusted stamp counts as {@code max(stamp, now − δ)}, so stamping the
     * distant past gains at most δ. Unclamped (the model's rank), it beats any commit of the last X.
     */
    @Test
    void aTrustedStampGainsAtMostDeltaOfPrecedence() throws IOException {
        long delta = 3;
        for (boolean clamp : new boolean[] {false, true}) {
            try (Bench b = new Bench(X, W, clamp ? delta : Long.MAX_VALUE)) {
                b.clock.advance(100);
                CommitRequest pastStamp = commit(1, 1, 95, 0, true, false, 7);       // claims 0, ranks as 97
                CommitRequest arrivedAt96 = commit(2, 2, 95, 96, false, false, 7);   // honest, 4 ticks ago
                CommitRequest arrivedAt98 = commit(3, 3, 95, 98, false, false, 8);   // 2 ticks ago, other key
                CommitRequest pastStamp2 = commit(4, 4, 95, 0, true, false, 8);
                Map<Long, Outcome> o = b.step(pastStamp, arrivedAt96, arrivedAt98, pastStamp2);
                assertEquals(!clamp, o.get(1L).committed(), "clamped, a stamp of 0 does not beat one 4 ticks old");
                assertEquals(clamp, o.get(2L).committed());
                assertTrue(o.get(4L).committed(), "within δ, the trusted stamp still wins: its gain is at most δ");
                assertFalse(o.get(3L).committed());
            }
        }
    }

    /**
     * {@code starvation} (Liveness.lean): a client retries forever and loses every round, to a rival on the same key
     * that begins one tick later and lands in the same batch. Documented, not fixed: architecture.md §17 Q14.
     */
    @Test
    void aRetryingClientCanLoseEveryRound() throws IOException {
        try (Bench b = bench()) {
            long idem = 1000;
            for (int round = 0; round < 200; round++) {
                long c = b.clock.value();
                CommitRequest loser = commit(0, idem++, c, c, false, false, 5);
                CommitRequest rival = commit(1, idem++, c + 1, c + 1, false, false, 5);
                b.clock.advance(1);
                Map<Long, Outcome> o = b.step(loser, rival);
                assertTrue(o.get(1L).committed(), "round " + round);
                assertInstanceOf(Outcome.Conflict.class, o.get(0L), "round " + round);
            }
        }
    }

    @Test
    void submittedCommitsAreAnsweredAfterTheForce() throws Exception {
        try (Bench b = bench()) {
            CompletableFuture<Outcome> f = b.sequencer.submit(commit(1, 1, 0, 0, false, false, 7));
            assertFalse(f.isDone());
            assertTrue(b.sequencer.step());
            assertEquals(committed(1), f.get());
            assertFalse(b.sequencer.step(), "nothing left");
            Timestamp before = b.clock.current();
            assertEquals(Map.of(7L, 1L), b.visible(7, 7, before.wallMicros()));
        }
    }

    /**
     * Slice 2 plan §7.4: a guarded key or range conflicts like a written key with any version after the snapshot,
     * committed, in flight or accepted earlier in the batch, and with nothing else.
     */
    @Test
    void guardsConflictLikeWrites() throws IOException {
        try (Bench b = bench()) {
            assertEquals(committed(1), b.step(commit(1, 1, 0, 0, false, false, 7)).get(1L));
            b.clock.advance(2);
            // Committed after the snapshot: a key guard and a covering range guard conflict, a missing range does not.
            assertInstanceOf(Outcome.Conflict.class,
                    b.step(commit(2, 2, 0, 2, false, false, List.of(new long[] {7}), 8)).get(2L));
            assertInstanceOf(Outcome.Conflict.class,
                    b.step(commit(3, 3, 0, 2, false, false, List.of(new long[] {5, 7}), 8)).get(3L));
            assertTrue(b.step(commit(4, 4, 0, 2, false, false, List.of(new long[] {8, 9}, new long[] {6}), 3))
                    .get(4L).committed(), "nothing in the guarded range or key was written");
            assertTrue(b.step(commit(5, 5, 1, 2, false, false, List.of(new long[] {7}), 9)).get(5L).committed(),
                    "a snapshot at the version is not after it");
            // Accepted earlier in the same batch: the guard of the lower-ranked commit sees it.
            b.clock.advance(5);
            long now = b.clock.value();
            Map<Long, Outcome> o = b.step(commit(6, 6, now, now, false, false, 20),
                    commit(7, 7, now - 1, now, false, false, List.of(new long[] {18, 22}), 30));
            assertTrue(o.get(6L).committed(), o.toString());
            assertInstanceOf(Outcome.Conflict.class, o.get(7L), "a write accepted earlier in the batch: " + o);
            // In flight from an earlier, unpublished batch.
            b.clock.advance(5);
            now = b.clock.value();
            List<Sequencer.Decided> first = b.sequencer.prepare(List.of(commit(8, 8, now, now, false, false, 40)));
            assertTrue(first.getFirst().outcome().committed());
            List<Sequencer.Decided> second = b.sequencer.prepare(
                    List.of(commit(9, 9, now, now, false, false, List.of(new long[] {40}), 41)));
            assertInstanceOf(Outcome.Conflict.class, second.getFirst().outcome(), "a write in flight");
            b.sequencer.publish();
            // A tombstone counts: a delete in the range is a write after the snapshot.
            b.clock.advance(5);
            Timestamp snap = b.clock.current();
            CommitRequest delete = new CommitRequest(10, Bench.key(10), snap, snap, false, false,
                    List.of(dev.vexelray.knowledge.storage.log.CommitRecord.Write.delete(Bench.OBJECT, Bench.key(50))),
                    List.of(), List.of(), List.of());
            assertTrue(b.step(delete).get(10L).committed());
            b.clock.advance(1);
            assertInstanceOf(Outcome.Conflict.class, b.step(commit(11, 11, snap.wallMicros(), snap.wallMicros(),
                    false, false, List.of(new long[] {49, 51}), 60)).get(11L));
        }
    }
}
