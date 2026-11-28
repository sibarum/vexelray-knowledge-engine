package dev.vexelray.knowledge.encoding;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checksummed framing: whole frames read back, a cut frame is a torn tail, a damaged one is caught. */
final class FramesTest {

    static final int MAX = 1 << 20;

    @Test
    void framesReadBackInOrder() {
        Random r = new Random(41);
        ByteWriter out = new ByteWriter();
        List<byte[]> payloads = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            byte[] p = new byte[i % 7 == 0 ? r.nextInt(400) : r.nextInt(20)];
            r.nextBytes(p);
            payloads.add(p);
            int before = out.size();
            Frames.write(out, i % 256, p);
            assertEquals(Frames.size(p.length), out.size() - before);
        }
        byte[] bytes = out.toByteArray();
        int at = 0;
        for (int i = 0; i < payloads.size(); i++) {
            Frames.Frame f = assertInstanceOf(Frames.Frame.class, Frames.read(bytes, at, bytes.length, MAX));
            assertEquals(i % 256, f.type());
            assertArrayEquals(payloads.get(i), f.payload());
            at = f.end();
        }
        assertEquals(bytes.length, at);
        assertInstanceOf(Frames.Truncated.class, Frames.read(bytes, at, bytes.length, MAX), "nothing after the last");
    }

    @Test
    void aCutFrameIsTruncated() {
        ByteWriter out = new ByteWriter();
        Frames.write(out, 7, new byte[200]);         // a two-byte length, so cuts land inside it too
        byte[] bytes = out.toByteArray();
        for (int cut = 0; cut < bytes.length; cut++) {
            assertInstanceOf(Frames.Truncated.class, Frames.read(bytes, 0, cut, MAX), "cut at " + cut);
        }
    }

    /** Every single-bit error anywhere in a frame, length included, is caught: never read as a frame. */
    @Test
    void everyFlippedBitIsCaught() {
        Random r = new Random(42);
        for (int n : new int[] {0, 1, 5, 126, 127, 128, 300}) {
            byte[] payload = new byte[n];
            r.nextBytes(payload);
            ByteWriter out = new ByteWriter();
            Frames.write(out, 3, payload);
            byte[] bytes = out.toByteArray();
            for (int bit = 0; bit < bytes.length * 8; bit++) {
                byte[] bad = bytes.clone();
                bad[bit / 8] ^= (byte) (1 << (bit % 8));
                Frames.Read read = Frames.read(bad, 0, bad.length, MAX);
                assertTrue(read instanceof Frames.Corrupt || read instanceof Frames.Truncated,
                        "bit " + bit + " of a " + n + "-byte payload read as " + read);
            }
        }
    }

    @Test
    void impossibleLengthsAreCorrupt() {
        assertInstanceOf(Frames.Corrupt.class, Frames.read(new byte[] {0, 0, 0, 0, 0}, 0, 5, MAX), "length 0");
        ByteWriter out = new ByteWriter();
        Frames.write(out, 1, new byte[100]);
        byte[] bytes = out.toByteArray();
        assertInstanceOf(Frames.Corrupt.class, Frames.read(bytes, 0, bytes.length, 99), "over the caller's limit");
        assertInstanceOf(Frames.Frame.class, Frames.read(bytes, 0, bytes.length, 100));
        byte[] overlong = {(byte) 0x81, 0x00, 0, 0, 0, 0, 1};
        assertInstanceOf(Frames.Corrupt.class, Frames.read(overlong, 0, overlong.length, MAX), "overlong length");
        byte[] huge = new byte[16];
        Arrays.fill(huge, 0, 10, (byte) 0xFF);
        assertInstanceOf(Frames.Corrupt.class, Frames.read(huge, 0, huge.length, MAX), "65-bit length");
    }
}
