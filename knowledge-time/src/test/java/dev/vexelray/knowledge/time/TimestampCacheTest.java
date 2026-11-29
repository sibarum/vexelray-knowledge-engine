package dev.vexelray.knowledge.time;

import dev.vexelray.knowledge.api.Timestamp;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The timestamp cache against an exact reference, the record of every read (as the Lean model keeps it): equal while
 * nothing is evicted, never below it once something is, answers that never fall, and size within capacity.
 */
final class TimestampCacheTest {

    static final Timestamp START = Timestamp.ofMicros(100);

    /** Every key of up to three bytes over a small alphabet that includes 0x00 and 0xFF. */
    static final List<byte[]> KEYS = new ArrayList<>();

    static {
        byte[] alphabet = {0x00, 0x01, 0x02, (byte) 0xFF};
        KEYS.add(new byte[0]);
        for (int len = 1; len <= 3; len++) {
            int n = (int) Math.pow(alphabet.length, len);
            for (int i = 0; i < n; i++) {
                byte[] k = new byte[len];
                for (int p = 0, v = i; p < len; p++, v /= alphabet.length) {
                    k[p] = alphabet[v % alphabet.length];
                }
                KEYS.add(k);
            }
        }
    }

    /** A read the reference remembers: every key in {@code [from, to)}. */
    record Read(byte[] from, byte[] to, Timestamp ts) {

        boolean covers(byte[] key) {
            return Arrays.compareUnsigned(from, key) <= 0 && (to == null || Arrays.compareUnsigned(key, to) < 0);
        }

        boolean meets(byte[] a, byte[] b) {
            return (b == null || Arrays.compareUnsigned(from, b) < 0) && (to == null || Arrays.compareUnsigned(to, a) > 0);
        }
    }

    static Timestamp exact(List<Read> reads, byte[] key) {
        Timestamp max = START;
        for (Read r : reads) {
            if (r.covers(key)) {
                max = Timestamp.max(max, r.ts());
            }
        }
        return max;
    }

    static Timestamp exact(List<Read> reads, byte[] a, byte[] b) {
        Timestamp max = START;
        for (Read r : reads) {
            if (r.meets(a, b)) {
                max = Timestamp.max(max, r.ts());
            }
        }
        return max;
    }

    @Test
    void withRoomItIsExact() {
        Random r = new Random(81);
        for (int run = 0; run < 300; run++) {
            TimestampCache cache = new TimestampCache(100_000, START);
            List<Read> reads = new ArrayList<>();
            for (int step = 0; step < 60; step++) {
                apply(cache, reads, r);
            }
            for (byte[] k : KEYS) {
                assertEquals(exact(reads, k), cache.maxFor(k), Arrays.toString(k));
            }
            for (int q = 0; q < 50; q++) {
                byte[] a = key(r);
                byte[] b = r.nextInt(5) == 0 ? null : key(r);
                if (b == null || Arrays.compareUnsigned(a, b) < 0) {
                    assertEquals(exact(reads, a, b), cache.maxFor(a, b), Arrays.toString(a) + ".." + Arrays.toString(b));
                }
            }
            assertEquals(START, cache.lowWater());
        }
    }

    @Test
    void boundedItAnswersAtLeastTheExactAndNeverFalls() {
        Random r = new Random(82);
        for (int run = 0; run < 200; run++) {
            int capacity = 1 + r.nextInt(8);
            TimestampCache cache = new TimestampCache(capacity, START);
            List<Read> reads = new ArrayList<>();
            Timestamp[] previous = new Timestamp[KEYS.size()];
            Arrays.fill(previous, START);
            for (int step = 0; step < 80; step++) {
                apply(cache, reads, r);
                assertTrue(cache.size() <= capacity);
                for (int i = 0; i < KEYS.size(); i++) {
                    Timestamp now = cache.maxFor(KEYS.get(i));
                    assertTrue(now.compareTo(exact(reads, KEYS.get(i))) >= 0, "below a served read");
                    assertTrue(now.compareTo(previous[i]) >= 0, "an answer fell");
                    assertTrue(now.compareTo(cache.lowWater()) >= 0);
                    previous[i] = now;
                }
            }
            assertTrue(cache.lowWater().isAfter(START) || reads.size() <= capacity, "nothing was evicted");
        }
    }

    @Test
    void aPointReadCoversOnlyItsKey() {
        TimestampCache cache = new TimestampCache(10, START);
        Timestamp t = Timestamp.ofMicros(500);
        cache.recordRead(new byte[] {1}, t);
        assertEquals(t, cache.maxFor(new byte[] {1}));
        assertEquals(START, cache.maxFor(new byte[] {1, 0}), "the next key up is not covered");
        assertEquals(START, cache.maxFor(new byte[] {0, (byte) 0xFF}));
        assertEquals(START, cache.maxFor(new byte[] {2}));
    }

    @Test
    void aScanCoversKeysNotYetWritten() {
        TimestampCache cache = new TimestampCache(10, START);
        Timestamp t = Timestamp.ofMicros(700);
        cache.recordRange(new byte[] {1}, new byte[] {2}, t);
        assertEquals(t, cache.maxFor(new byte[] {1, 5, 5}), "an insert into a scanned range goes above the scan");
        assertEquals(START, cache.maxFor(new byte[] {2}), "the end is exclusive");
        cache.recordRange(new byte[] {9}, null, t.next());
        assertEquals(t.next(), cache.maxFor(new byte[] {(byte) 0xFF, (byte) 0xFF}), "an open end covers everything above");
    }

    @Test
    void theKeyPassedInMayBeReusedByTheCaller() {
        TimestampCache cache = new TimestampCache(10, START);
        byte[] key = {1};
        cache.recordRead(key, Timestamp.ofMicros(900));
        key[0] = 7;
        assertEquals(Timestamp.ofMicros(900), cache.maxFor(new byte[] {1}));
        assertEquals(START, cache.maxFor(new byte[] {7}));
    }

    static void apply(TimestampCache cache, List<Read> reads, Random r) {
        Timestamp ts = new Timestamp(50 + r.nextInt(200), r.nextInt(3));
        if (r.nextBoolean()) {
            byte[] k = key(r);
            cache.recordRead(k, ts);
            reads.add(new Read(k, Arrays.copyOf(k, k.length + 1), ts));
        } else {
            byte[] a = key(r);
            byte[] b = r.nextInt(5) == 0 ? null : key(r);
            cache.recordRange(a, b, ts);
            if (b == null || Arrays.compareUnsigned(a, b) < 0) {
                reads.add(new Read(a, b, ts));
            }
        }
    }

    static byte[] key(Random r) {
        return KEYS.get(r.nextInt(KEYS.size())).clone();
    }
}
