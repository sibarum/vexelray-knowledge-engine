package dev.vexelray.knowledge.encoding;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class VarintTest {

    @Test
    void roundTripsAtEveryWidth() {
        Random r = new Random(31);
        for (int bits = 0; bits <= 64; bits++) {
            long top = bits == 0 ? 0 : -1L >>> (64 - bits);
            for (long v : new long[] {top, top + 1, top >>> 1, bits == 64 ? r.nextLong() : r.nextLong() & top}) {
                ByteWriter out = new ByteWriter();
                Varint.write(out, v);
                assertEquals(Varint.size(v), out.size(), Long.toUnsignedString(v));
                ByteReader in = new ByteReader(out.toByteArray());
                assertEquals(v, Varint.read(in));
                assertFalse(in.hasRemaining());
            }
        }
        assertEquals(1, Varint.size(0));
        assertEquals(1, Varint.size(127));
        assertEquals(2, Varint.size(128));
        assertEquals(10, Varint.size(-1));
    }

    @Test
    void refusesEveryEncodingButTheShortest() {
        assertThrows(MalformedException.class, () -> read(0x80, 0x00), "zero in two bytes");
        assertThrows(MalformedException.class, () -> read(0x81, 0x80, 0x00), "one in three bytes");
        assertThrows(MalformedException.class, () -> read(0x80), "truncated");
        assertThrows(MalformedException.class,
                () -> read(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x02), "65 bits");
        assertThrows(MalformedException.class,
                () -> read(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x81, 0x00), "eleven bytes");
        assertEquals(-1L, read(0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x01));
        assertThrows(MalformedException.class, () -> Varint.readLength(new ByteReader(new byte[] {(byte) 0x81, 1}), 128));
    }

    static long read(int... bytes) {
        byte[] b = new byte[bytes.length];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) bytes[i];
        }
        return Varint.read(new ByteReader(b));
    }
}
