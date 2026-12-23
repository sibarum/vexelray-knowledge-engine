package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.ManualClock;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 1 plan §8.1, entity IDs: sequence exhaustion within a millisecond borrows the next one; IDs are unique across
 * crashes and restarts, including IDs handed to transactions that aborted; the generator resumes above its last
 * reservation.
 */
final class IdGeneratorTest {

    static final long T0 = 1_800_000_000_000L;          // milliseconds

    record Node(VersionStore store, Sequencer sequencer, IdGenerator generator) {
        /** A node whose commit clock, like the engine's HLC, never runs back across restarts. */
        static final NatClock COMMITS = new NatClock(0);

        static Node open(FaultyFileIO io, ManualClock clock, long waitMillis) throws IOException {
            VersionStore store = VersionStore.open(io, Bench.STORE);
            Sequencer s = Sequencer.open(store, COMMITS, SequencerConfig.DEFAULT, Timestamp.ZERO,
                    Sequencer::describeRaw);
            IdGenerator g = IdGenerator.open(store, clock, 7, waitMillis);
            s.systemWriter(g);
            s.publish();                                // its first reservation
            return new Node(store, s, g);
        }
    }

    @Test
    void anExhaustedSequenceBorrowsTheNextMillisecond() throws IOException {
        ManualClock clock = new ManualClock(T0 * 1000);
        Node n = Node.open(new FaultyFileIO(), clock, 1000);
        Id previous = null;
        for (int i = 0; i < 70_000; i++) {
            Id id = n.generator().next(16);
            if (previous != null) {
                assertTrue(previous.compareTo(id) < 0, "in order");
            }
            previous = id;
            assertEquals(i < 65_536 ? T0 : T0 + 1, id.timestampMillis(), "id " + i);
            assertEquals(i % 65_536, id.sequence());
            assertEquals(7, id.generator());
            assertEquals(16, id.classifier());
            assertTrue(id.fitsIn96Bits());
        }
        n.store().close();
    }

    @Test
    void aRestartResumesAboveTheLastReservation() throws IOException {
        ManualClock clock = new ManualClock(T0 * 1000);
        FaultyFileIO io = new FaultyFileIO();
        Node n = Node.open(io, clock, 1000);
        Id last = n.generator().next(16);
        long reserved = n.generator().reservedUntil();
        n.store().close();
        clock.set((T0 - 60_000) * 1000);                // and the clock steps back a minute
        Node again = Node.open(io, clock, 1000);
        Id next = again.generator().next(16);
        assertTrue(next.timestampMillis() > reserved, next.timestampMillis() + " after " + reserved);
        assertTrue(next.compareTo(last) > 0);
        again.store().close();
    }

    /**
     * With the clock stepped back, a shard still writes its reservation above the last one, though that was flushed to
     * a segment, so the next life resumes above everything issued.
     */
    @Test
    void aReservationWrittenAfterTheClockSteppedBackStillCounts() throws IOException {
        ManualClock clock = new ManualClock(T0 * 1000);
        FaultyFileIO io = new FaultyFileIO();
        ShardSettings settings = ShardSettings.defaults().with(clock);
        for (long millis : new long[] {T0 + 60_000, T0, T0 + 30_000}) {
            clock.set(millis * 1000);
            Shard shard = Shard.open(io, settings);
            long before = shard.leader().generator.reservedUntil();
            Id id = shard.leader().generator.next(16);
            assertTrue(id.timestampMillis() >= T0 + 60_000, "above the first life's: " + id.timestampMillis());
            assertEquals(before, reserved(shard), "the newest row is the latest reservation");
            shard.store.freeze();
            while (shard.store.flushStep()) {
                // to a segment, so that no record of it is left in the log read
            }
            shard.close();
        }
    }

    private static long reserved(Shard shard) throws IOException {
        IdGenerator again = IdGenerator.open(shard.store, new ManualClock(0), 7, 1000);
        return again.reservedUntil();
    }

    @Test
    void anAllocationBeyondTheReservationWaitsForTheNextForce() throws Exception {
        ManualClock clock = new ManualClock(T0 * 1000);
        Node n = Node.open(new FaultyFileIO(), clock, 10_000);
        clock.advance(IdGenerator.RESERVE_MILLIS * 1000 + 5_000_000);
        CompletableFuture<Id> waiting = CompletableFuture.supplyAsync(() -> n.generator().next(16));
        Thread.sleep(50);
        assertFalse(waiting.isDone(), "past its reservation, it waits");
        assertTrue(n.generator().wants());
        assertTrue(n.sequencer().step(), "a step with no commits still forces the renewal");
        Id id = waiting.get(10, TimeUnit.SECONDS);
        assertTrue(id.timestampMillis() <= n.generator().reservedUntil());
        n.store().close();
    }

    /** Seeded runs: allocate, step, move the clock both ways, crash with random losses; no ID is ever issued twice. */
    @Test
    void noIdIsIssuedTwiceAcrossCrashes() throws IOException {
        for (long seed = 0; seed < 150; seed++) {
            Random r = new Random(seed);
            ManualClock clock = new ManualClock(T0 * 1000);
            FaultyFileIO io = new FaultyFileIO();
            Set<Id> issued = new HashSet<>();
            for (int life = 0; life < 6; life++) {
                io.crashAfter(1 + r.nextInt(50));       // opening takes about a dozen, the vote included
                try {
                    Node n = Node.open(io, clock, 1);
                    for (int act = 0; act < 300; act++) {      // then the power is cut, if nothing crashed first
                        int a = r.nextInt(10);
                        if (a < 6) {
                            for (int i = r.nextInt(50); i > 0; i--) {
                                Id id;
                                try {
                                    id = n.generator().next(16);
                                } catch (EngineException beyond) {
                                    n.sequencer().step();       // the renewal it waits for
                                    continue;
                                }
                                assertTrue(issued.add(id), "seed " + seed + ": " + id + " issued twice");
                            }
                        } else if (a < 8) {
                            clock.advance((r.nextInt(3) - 1) * (long) r.nextInt(8_000_000));
                        } else {
                            n.sequencer().step();
                        }
                    }
                } catch (IOException crashed) {
                    assertTrue(io.crashed(), "seed " + seed + ": " + crashed);
                }
                io.restart(survival(r));
            }
            assertTrue(issued.size() > 50, "seed " + seed + " issued only " + issued.size());
        }
    }

    /** Random losses at a crash: anything from nothing to everything unforced, sometimes torn. */
    static FaultyFileIO.Survival survival(Random r) {
        int mode = r.nextInt(4);
        return new FaultyFileIO.Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return mode == 0 ? 0 : mode == 1 ? pending : r.nextInt(pending + 1);
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return mode == 0 ? 0 : mode == 1 ? unforced : r.nextInt(unforced + 1);
            }

            @Override
            public boolean damaged(String name) {
                return mode >= 2 && r.nextBoolean();
            }
        };
    }
}
