package dev.vexelray.knowledge.time;

import dev.vexelray.knowledge.api.Timestamp;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 1 plan §8.1: HLC monotonicity and {@code max_offset} refusal under a {@link ManualClock}. */
final class HlcTest {

    static final long MAX_OFFSET = 500_000;           // 500 ms, slice 1 plan §4

    /**
     * Random clock moves (forward, backward, none) and random events. Every timestamp issued is above everything
     * issued or accepted before; a refusal changes nothing; the HLC never leads the highest physical time seen by
     * more than {@code max_offset} ({@code hlc_lead}).
     */
    @Test
    void monotonicAndBoundedWhateverThePhysicalClockDoes() {
        Random r = new Random(61);
        for (int run = 0; run < 200; run++) {
            ManualClock clock = new ManualClock(1_000_000_000L);
            Hlc hlc = new Hlc(clock, MAX_OFFSET);
            Timestamp last = Timestamp.ZERO;
            long highestPhysical = clock.nowMicros();
            int refused = 0;
            for (int step = 0; step < 2_000; step++) {
                switch (r.nextInt(4)) {
                    case 0 -> clock.advance(r.nextInt(1000));
                    case 1 -> clock.advance(-r.nextInt(1000));     // an NTP step back
                    default -> {
                    }
                }
                highestPhysical = Math.max(highestPhysical, clock.nowMicros());
                Timestamp t;
                if (r.nextBoolean()) {
                    t = hlc.now();
                } else {
                    long ahead = r.nextInt(3) == 0 ? MAX_OFFSET + 1 + r.nextInt(1000) : r.nextLong(MAX_OFFSET + 1);
                    Timestamp observed = new Timestamp(clock.nowMicros() + ahead - 500, r.nextInt(3));
                    try {
                        t = hlc.observe(observed);
                        assertTrue(t.isAfter(observed), t + " not above observed " + observed);
                    } catch (ClockOffsetException e) {
                        assertTrue(observed.wallMicros() > clock.nowMicros() + MAX_OFFSET);
                        assertEquals(last, hlc.current(), "a refusal changes nothing");
                        refused++;
                        continue;
                    }
                }
                assertTrue(t.isAfter(last), t + " not above " + last);
                assertTrue(t.wallMicros() >= clock.nowMicros(), "behind the physical clock");
                assertTrue(t.wallMicros() <= highestPhysical + MAX_OFFSET, "leads by more than max_offset");
                assertEquals(t, hlc.current());
                last = t;
            }
            assertTrue(refused > 0);
        }
    }

    @Test
    void refusesExactlyBeyondMaxOffset() {
        ManualClock clock = new ManualClock(10_000_000);
        Hlc hlc = new Hlc(clock, MAX_OFFSET);
        Timestamp edge = Timestamp.ofMicros(10_000_000 + MAX_OFFSET);
        Timestamp beyond = Timestamp.ofMicros(10_000_000 + MAX_OFFSET + 1);
        assertTrue(hlc.withinOffset(edge));
        assertTrue(!hlc.withinOffset(beyond));
        Timestamp before = hlc.now();
        ClockOffsetException e = assertThrows(ClockOffsetException.class, () -> hlc.observe(beyond));
        assertEquals(beyond, e.observed());
        assertEquals(before, hlc.current());
        assertEquals(edge.next(), hlc.observe(edge), "at the bound it is taken");
    }

    @Test
    void followsPhysicalTimeAndCountsWithinAMicrosecond() {
        ManualClock clock = new ManualClock(5_000);
        Hlc hlc = new Hlc(clock, MAX_OFFSET);
        assertEquals(new Timestamp(5_000, 0), hlc.now());
        assertEquals(new Timestamp(5_000, 1), hlc.now());
        clock.set(4_000);
        assertEquals(new Timestamp(5_000, 2), hlc.now(), "never back");
        clock.set(9_000);
        assertEquals(new Timestamp(9_000, 0), hlc.now());
        assertEquals(new Timestamp(9_100, 4), hlc.observe(new Timestamp(9_100, 3)));
        assertEquals(new Timestamp(9_100, 5), hlc.now());
    }

    @Test
    void aRestartedClockIssuesAboveItsFloor() {
        ManualClock clock = new ManualClock(1_000);
        Hlc hlc = new Hlc(clock, MAX_OFFSET, new Timestamp(2_000, 7));
        assertEquals(new Timestamp(2_000, 8), hlc.now());
    }

    @Test
    void aFullCounterSpillsIntoTheNextMicrosecond() {
        assertEquals(new Timestamp(8, 0), new Timestamp(7, Integer.MAX_VALUE).next());
        ManualClock clock = new ManualClock(7);
        Hlc hlc = new Hlc(clock, MAX_OFFSET, new Timestamp(7, Integer.MAX_VALUE - 1));
        assertEquals(new Timestamp(7, Integer.MAX_VALUE), hlc.now());
        assertEquals(new Timestamp(8, 0), hlc.now());
    }

    @Test
    void threadsNeverShareATimestamp() throws InterruptedException {
        ManualClock clock = new ManualClock(1);                // frozen: every timestamp comes from the counter
        Hlc hlc = new Hlc(clock, MAX_OFFSET);
        List<Timestamp> all = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            threads.add(Thread.ofPlatform().start(() -> {
                List<Timestamp> mine = new ArrayList<>();
                for (int k = 0; k < 20_000; k++) {
                    mine.add(hlc.now());
                }
                all.addAll(mine);
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        Set<Timestamp> distinct = new HashSet<>(all);
        assertEquals(80_000, distinct.size());
    }
}
