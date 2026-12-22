package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static dev.vexelray.knowledge.txn.Bench.commit;
import static dev.vexelray.knowledge.txn.Bench.hold;
import static dev.vexelray.knowledge.txn.Bench.key;
import static dev.vexelray.knowledge.txn.Bench.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Claims in the sequencer (slice 6 plan §6.2). {@code DifferentialTest} holds the rules to the Lean model; this holds
 * {@link Claims}' spans to a plain list of what was claimed, and covers what the model leaves out: the order within a
 * batch, the queue, what a refusal says, and a restart.
 */
final class ClaimsTest {

    static final long X = 10;

    private static Bench bench() throws IOException {
        return new Bench(X, 600, Long.MAX_VALUE);
    }

    private static CommitRequest plain(long id, long at, long... writes) {
        return commit(id, id, at, at, false, false, writes);
    }

    private static CommitRequest owned(long owner, long id, long snapshot, List<long[]> guards, long... writes) {
        return commit(owner, id, id, snapshot, snapshot, false, true, guards, writes);
    }

    private static Outcome refusal(ClaimRequest.Grant g) {
        return assertInstanceOf(ClaimRequest.Grant.Refused.class, g).why();
    }

    // ---- the spans ----

    /** One claim as asked for: what the model's list holds. */
    record Held(long owner, long lo, long hi, ClaimRequest.Kind kind, long since) {
        boolean covers(long k) {
            return lo <= k && k <= hi;
        }
    }

    @Test
    void spansAnswerWhatAPlainListOfClaimsDoes() {
        for (int seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            Claims claims = new Claims();
            List<Held> list = new ArrayList<>();
            for (int step = 1; step <= 60; step++) {
                long owner = 1 + r.nextInt(3);
                if (r.nextInt(12) == 0) {
                    claims.release(owner);
                    list.removeIf(h -> h.owner == owner);
                } else {
                    long lo = r.nextInt(20);
                    long hi = r.nextInt(3) == 0 ? lo + r.nextInt(8) : lo;
                    ClaimRequest.Kind kind = r.nextBoolean() ? ClaimRequest.Kind.WRITE : ClaimRequest.Kind.HOLD;
                    ClaimRequest.Want want = new ClaimRequest.Want(
                            lo == hi && r.nextBoolean() ? Bench.item(lo) : Bench.item(lo, hi), kind);
                    boolean clash = list.stream().anyMatch(h -> h.owner != owner && h.lo <= hi && lo <= h.hi
                            && (h.kind == ClaimRequest.Kind.WRITE || kind == ClaimRequest.Kind.WRITE));
                    String what = "seed " + seed + " step " + step + " " + kind + " " + lo + ".." + hi + " " + list;
                    assertEquals(clash, claims.inTheWay(owner, want) != null, what);
                    if (!clash) {
                        claims.grant(owner, List.of(want), NatClock.ts(step));
                        list.add(new Held(owner, lo, hi, kind, step));
                    }
                }
                for (long o = 0; o <= 3; o++) {
                    long asker = o;
                    assertEquals(list.stream().anyMatch(h -> h.owner == asker), claims.holding(o));
                    for (long k = 0; k < 28; k++) {
                        long at = k;
                        List<Held> others = list.stream().filter(h -> h.owner != asker && h.covers(at)).toList();
                        Claims.InTheWay found = claims.claimed(o, Bench.OBJECT, key(k));
                        String what = "seed " + seed + " step " + step + " key " + k + " for " + o + " " + list;
                        assertEquals(others.isEmpty(), found == null, what);
                        if (found != null) {
                            // The first claim of its owner and kind on the key, whichever owner was asked about.
                            assertTrue(others.stream().anyMatch(h -> others.stream().filter(g -> g.owner == h.owner
                                    && g.kind == h.kind).mapToLong(Held::since).min().orElseThrow()
                                    == found.since().wallMicros()), what + " since " + found.since());
                        }
                    }
                }
                assertEquals(list.isEmpty(), claims.isEmpty());
            }
        }
    }

    @Test
    void aRangeToTheEndOfAnObjectCoversThatObjectAlone() {
        Claims claims = new Claims();
        claims.grant(1, List.of(new ClaimRequest.Want(new CommitRequest.RangeRead(5, new byte[] {3}, null),
                ClaimRequest.Kind.WRITE)), NatClock.ts(1));
        assertNull(claims.claimed(2, 5, new byte[] {2, 9}));
        assertNotNull(claims.claimed(2, 5, new byte[] {3}));
        assertNotNull(claims.claimed(2, 5, new byte[] {(byte) 0xFF, 1}));
        assertNull(claims.claimed(2, 6, new byte[] {4}));
        assertNull(claims.claimed(1, 5, new byte[] {4}), "its owner's own");
        // A key's span ends right after it: longer keys that begin with it are others.
        claims.grant(1, List.of(new ClaimRequest.Want(new CommitRequest.KeyRead(7, new byte[] {1}),
                ClaimRequest.Kind.HOLD)), NatClock.ts(2));
        assertNotNull(claims.claimed(2, 7, new byte[] {1}));
        assertNull(claims.claimed(2, 7, new byte[] {1, 0}));
    }

    // ---- in the sequencer ----

    @Test
    void aClaimedCommitOutlivesTheDeadlineAndNobodyElseWritesWhatItClaimed() throws IOException {
        try (Bench b = bench()) {
            b.step(plain(1, 0, 4));
            long at = b.clock.value();
            assertEquals(new ClaimRequest.Grant.Granted(NatClock.ts(at)), b.ask(b.claim(7, null, write(4), hold(2))));
            for (int i = 0; i < 5; i++) {
                b.clock.advance(X);
                long now = b.clock.value();
                Map<Long, Outcome> o = b.step(plain(10 + 3 * i, now, 4, 5), plain(11 + 3 * i, now, 2),
                        plain(12 + 3 * i, now, 6));
                assertEquals(new Outcome.Claimed(List.of(Sequencer.describeRaw(Bench.OBJECT, key(4))), NatClock.ts(at)),
                        o.get(10L + 3 * i), "a write claim, naming the claimed row alone");
                assertInstanceOf(Outcome.Claimed.class, o.get(11L + 3 * i), "a hold refuses writes too");
                assertTrue(o.get(12L + 3 * i).committed(), "nobody claimed 6");
            }
            assertTrue(b.step(owned(7, 90, at, List.of(new long[] {2}), 4)).get(90L).committed(),
                    "five deadlines later");
            long now = b.clock.value();
            Map<Long, Outcome> o = b.step(plain(91, now, 4), plain(92, now, 2));
            assertTrue(o.get(91L).committed() && o.get(92L).committed(), "its commit released its claims: " + o);
        }
    }

    @Test
    void anEndedTransactionHasADeadlineAgain() throws IOException {
        try (Bench b = bench()) {
            b.ask(b.claim(7, null, write(4)));
            b.clock.advance(3 * X);
            b.release(7);
            assertInstanceOf(Outcome.DeadlineExceeded.class, b.step(owned(7, 1, 0, List.of(), 4)).get(1L));
            assertTrue(b.step(plain(2, b.clock.value(), 4)).get(2L).committed(), "and its claims are gone");
        }
    }

    @Test
    void aRefusedCommitKeepsItsClaimsUntilTheyAreReleased() throws IOException {
        try (Bench b = bench()) {
            b.ask(b.claim(7, null, write(4)));
            b.step(plain(1, 0, 5));
            assertInstanceOf(Outcome.Conflict.class, b.step(owned(7, 2, 0, List.of(), 4, 5)).get(2L),
                    "5 was not claimed");
            assertInstanceOf(Outcome.Claimed.class, b.step(plain(3, b.clock.value(), 4)).get(3L));
            b.release(7);
            assertTrue(b.step(plain(4, b.clock.value(), 4)).get(4L).committed());
        }
    }

    @Test
    void claimsAreAllOrNoneAndSayWhatIsInTheWay() throws IOException {
        try (Bench b = bench()) {
            b.step(plain(1, 0, 3));
            b.ask(b.claim(7, null, write(4), hold(8)));
            assertInstanceOf(ClaimRequest.Grant.Granted.class, b.ask(b.claim(8, null, hold(8))), "holds may overlap");
            Outcome why = refusal(b.ask(b.claim(8, null, write(6), hold(2, 5))));
            assertEquals(List.of(Sequencer.describeRaw(Bench.OBJECT, key(4))),
                    assertInstanceOf(Outcome.Claimed.class, why).rows());
            assertTrue(b.step(plain(2, b.clock.value(), 6)).get(2L).committed(), "6 was not claimed either");
            // With a snapshot: 3 was written at 1, after 0.
            assertInstanceOf(Outcome.Conflict.class, refusal(b.ask(b.claim(8, 0L, write(3)))));
            assertInstanceOf(Outcome.Conflict.class, refusal(b.ask(b.claim(8, 0L, write(1, 3)))));
            assertInstanceOf(ClaimRequest.Grant.Granted.class, b.ask(b.claim(8, 1L, write(3))));
        }
    }

    @Test
    void aClaimSeesWritesInFlightAndAcceptedInItsBatch() throws IOException {
        try (Bench b = bench()) {
            b.sequencer.prepare(List.of(plain(1, 0, 3)));
            assertInstanceOf(Outcome.Conflict.class, refusal(b.ask(b.claim(7, 0L, write(3)))), "in flight");
            b.sequencer.publish();
            b.clock.advance(1);
            long now = b.clock.value();
            // A newer snapshot and as high a rank: the commit comes first, and the claim meets it.
            CommitRequest first = commit(0, 2, 2, now, now, false, true, List.of(), 5);
            ClaimRequest claim = b.claim(7, now - 1, write(5));
            Sequencer.Batch o = b.sequencer.decide(List.of(claim, first));
            assertTrue(o.commits().getFirst().outcome().committed());
            assertInstanceOf(Outcome.Conflict.class, refusal(o.grants().get(claim)), "accepted in the batch");
        }
    }

    @Test
    void aBatchTakesClaimsInRankOrderWithItsCommits() throws IOException {
        try (Bench b = bench()) {
            b.clock.advance(5);
            // As a transaction begins, a claim ranks above every commit without priority.
            ClaimRequest claim = b.claim(7, null, write(4));
            Sequencer.Batch o = b.sequencer.decide(List.of(plain(1, 5, 4), claim));
            assertInstanceOf(ClaimRequest.Grant.Granted.class, o.grants().get(claim));
            assertInstanceOf(Outcome.Claimed.class, o.commits().getFirst().outcome());
            // Of two, the one that asked first; the order they arrived in the batch does not matter.
            ClaimRequest early = b.claim(9, null, write(6));
            b.clock.advance(1);
            ClaimRequest late = b.claim(8, null, write(6));
            o = b.sequencer.decide(List.of(late, early));
            assertInstanceOf(ClaimRequest.Grant.Granted.class, o.grants().get(early));
            assertInstanceOf(Outcome.Claimed.class, refusal(o.grants().get(late)));
        }
    }

    @Test
    void aReleaseComesBeforeItsBatchUnlessItsTransactionHasWorkInIt() throws IOException {
        try (Bench b = bench()) {
            b.ask(b.claim(7, null, write(4)));
            Sequencer.Batch o = b.sequencer.decide(List.of(plain(1, 0, 4), new Sequencer.Release(7)));
            assertTrue(o.commits().getFirst().outcome().committed(), "released first");
            // A commit sent before its transaction was closed is still exempt.
            b.ask(b.claim(8, null, write(5)));
            b.clock.advance(3 * X);
            o = b.sequencer.decide(List.of(owned(8, 2, 1, List.of(), 5), new Sequencer.Release(8)));
            assertTrue(o.commits().getFirst().outcome().committed(), "decided before its release");
            // A claim sent before its transaction was closed leaves nothing behind.
            b.sequencer.decide(List.of(b.claim(9, null, write(6)), new Sequencer.Release(9)));
            assertTrue(b.step(plain(3, b.clock.value(), 6)).get(3L).committed());
        }
    }

    @Test
    void queuedClaimsAreAnsweredOnceWhatCameBeforeThemCanBeRead() throws Exception {
        try (Bench b = bench()) {
            CompletableFuture<Outcome> earlier = b.sequencer.submit(commit(0, 1, 1, 0, 0, false, true, List.of(), 4));
            assertTrue(b.sequencer.step());
            CompletableFuture<Outcome> beside = b.sequencer.submit(plain(2, 1, 5));
            CompletableFuture<ClaimRequest.Grant> grant = b.sequencer.claim(b.claim(7, null, write(4)));
            assertFalse(grant.isDone());
            assertTrue(b.sequencer.step());
            Timestamp at = assertInstanceOf(ClaimRequest.Grant.Granted.class, grant.get()).at();
            assertTrue(earlier.get().committed() && beside.get().committed());
            assertFalse(b.sequencer.appliedWatermark().isBefore(at), "a snapshot taken now is after the grant");
            CompletableFuture<Void> gone = b.sequencer.release(7);
            assertTrue(b.sequencer.step());
            assertTrue(gone.isDone());
            assertTrue(b.step(plain(3, b.clock.value(), 4)).get(3L).committed());
            assertFalse(b.sequencer.step(), "nothing left");
        }
    }

    @Test
    void aFailedSequencerFailsClaimsAndReleases() throws Exception {
        Bench b = bench();
        b.sequencer.submit(plain(1, 0, 4));
        CompletableFuture<ClaimRequest.Grant> grant = b.sequencer.claim(b.claim(7, null, write(5)));
        CompletableFuture<Void> release = b.sequencer.release(8);
        b.store.close();
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, b.sequencer::step);
        assertTrue(grant.isCompletedExceptionally() && release.isCompletedExceptionally());
        assertTrue(b.sequencer.claim(b.claim(7, null, write(5))).isCompletedExceptionally());
        assertTrue(b.sequencer.release(7).isCompletedExceptionally());
    }

    @Test
    void aRestartEndsEveryClaimAndRemembersARefusal() throws IOException {
        try (Bench b = bench()) {
            b.ask(b.claim(7, null, write(4)));
            Outcome refused = b.step(plain(1, 0, 4)).get(1L);
            assertInstanceOf(Outcome.Claimed.class, refused);
            b.restart();
            assertEquals(new Outcome.Duplicate(refused), b.step(plain(1, 0, 4)).get(1L), "resent, it is answered as it was");
            assertTrue(b.step(plain(2, 0, 4)).get(2L).committed(), "no claims after a restart");
            b.clock.advance(3 * X);
            assertInstanceOf(Outcome.DeadlineExceeded.class, b.step(owned(7, 3, 0, List.of(), 5)).get(3L),
                    "and no exemption");
        }
    }
}
