package dev.vexelray.knowledge.time;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class TimestampTest {

    @Test
    void bytesOrderAsTimestampsAndRoundTrip() {
        Random r = new Random(71);
        for (int i = 0; i < 50_000; i++) {
            Timestamp a = random(r);
            Timestamp b = r.nextBoolean() ? new Timestamp(a.wallMicros(), r.nextInt(Integer.MAX_VALUE)) : random(r);
            assertEquals(Integer.signum(a.compareTo(b)), Integer.signum(Arrays.compareUnsigned(a.toBytes(), b.toBytes())),
                    a + " vs " + b);
            assertEquals(a, Timestamp.readFrom(a.toBytes(), 0));
        }
    }

    @Test
    void refusesNegativePartsAndClampsWindowsAtZero() {
        assertThrows(IllegalArgumentException.class, () -> new Timestamp(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> new Timestamp(0, -1));
        byte[] negative = new Timestamp(1, 1).toBytes();
        negative[0] = (byte) 0x80;
        assertThrows(IllegalArgumentException.class, () -> Timestamp.readFrom(negative, 0));
        assertEquals(Timestamp.ZERO, new Timestamp(5, 3).plusMicros(-10));
        assertEquals(new Timestamp(15, 3), new Timestamp(5, 3).plusMicros(10));
    }

    static Timestamp random(Random r) {
        return new Timestamp(r.nextLong() >>> 1 >>> r.nextInt(60), r.nextInt(4) == 0 ? 0 : r.nextInt(Integer.MAX_VALUE));
    }
}
