package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.Id;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 1 plan §8.1, entity IDs: byte order equals ID order, and a 96-bit ID padded to 128 bits keeps its value and
 * its order among other IDs. (Allocation, sequence exhaustion and uniqueness across restarts are the generator's,
 * in S5.)
 */
final class IdCodecTest {

    static final int RUNS = 50_000;

    @Test
    void twelveByteOrderIsIdOrder() {
        Random r = new Random(11);
        for (int i = 0; i < RUNS; i++) {
            Id a = random96(r);
            Id b = r.nextInt(4) == 0 ? nearby(a, r) : random96(r);
            assertEquals(Integer.signum(a.compareTo(b)),
                    Integer.signum(Arrays.compareUnsigned(IdCodec.toBytes(a), IdCodec.toBytes(b))), a + " vs " + b);
        }
    }

    /** A 96-bit ID sorts among 128-bit IDs exactly where its zero-padded form does. */
    @Test
    void paddingTo128BitsKeepsValueAndOrder() {
        Random r = new Random(12);
        for (int i = 0; i < RUNS; i++) {
            Id a = random96(r);
            Id b = r.nextBoolean() ? Id.of(a.timestampMillis(), a.classifier(), r.nextInt(), r.nextInt())
                    : Id.of(r.nextLong() >>> 16, r.nextInt(0x10000), r.nextInt(), r.nextInt());
            byte[] padded = Arrays.copyOf(IdCodec.toBytes(a), 16);
            assertArrayEquals(sixteen(a), padded, "the padded form is the 96-bit form and four zero bytes");
            assertEquals(Integer.signum(a.compareTo(b)), Integer.signum(Arrays.compareUnsigned(padded, sixteen(b))),
                    a + " vs " + b);
        }
    }

    @Test
    void roundTripsAndReadsZeroPadded() {
        Random r = new Random(13);
        for (int i = 0; i < RUNS; i++) {
            Id a = random96(r);
            assertEquals(a, IdCodec.fromBytes(IdCodec.toBytes(a)));
        }
        Id max = Id.of(Id.MAX_TIMESTAMP, Id.MAX_CLASSIFIER, Id.MAX_96_BIT_FIELD, Id.MAX_96_BIT_FIELD);
        byte[] all = new byte[12];
        Arrays.fill(all, (byte) 0xFF);
        assertArrayEquals(all, IdCodec.toBytes(max));
        assertTrue(IdCodec.fromBytes(all).fitsIn96Bits());
    }

    @Test
    void refusesA128BitIdAndAWrongLength() {
        assertThrows(IllegalArgumentException.class, () -> IdCodec.toBytes(Id.of(1, 1, 0x10000, 0)));
        assertThrows(IllegalArgumentException.class, () -> IdCodec.toBytes(Id.of(1, 1, 0, 0x10000)));
        assertThrows(MalformedException.class, () -> IdCodec.fromBytes(new byte[11]));
        assertThrows(MalformedException.class, () -> IdCodec.fromBytes(new byte[16]));
    }

    static Id random96(Random r) {
        return Id.of(r.nextLong() >>> 16, r.nextInt(0x10000), r.nextInt(0x10000), r.nextInt(0x10000));
    }

    /** An ID differing from {@code a} in one field, so that field decides the order. */
    static Id nearby(Id a, Random r) {
        return switch (r.nextInt(4)) {
            case 0 -> Id.of(Math.min(Id.MAX_TIMESTAMP, a.timestampMillis() + r.nextInt(3)), a.classifier(),
                    a.generator(), a.sequence());
            case 1 -> Id.of(a.timestampMillis(), r.nextInt(0x10000), a.generator(), a.sequence());
            case 2 -> Id.of(a.timestampMillis(), a.classifier(), r.nextInt(0x10000), a.sequence());
            default -> Id.of(a.timestampMillis(), a.classifier(), a.generator(), r.nextInt(0x10000));
        };
    }

    /** The 128-bit form's 16 bytes, big-endian, written here independently of the codec. */
    static byte[] sixteen(Id id) {
        byte[] b = new byte[16];
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (id.high() >>> (56 - 8 * i));
            b[8 + i] = (byte) (id.low() >>> (56 - 8 * i));
        }
        return b;
    }
}
