package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.time.Entropy;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.5, an HNSW graph's file: a graph read back is the same graph, node for node and link for link, and,
 * given its randomness from where it stopped, stays the same as one never written under the same later changes; bytes
 * of another declaration, cut short or with a link out of range are refused.
 */
final class HnswFileTest {

    static final int DIMS = 8;

    /** Randomness that counts its draws, as the engine's does. */
    static final class Counted implements Entropy {
        final Entropy inner;
        long draws;

        Counted(long seed) {
            inner = Entropy.seeded(seed);
        }

        @Override
        public long nextLong() {
            draws++;
            return inner.nextLong();
        }
    }

    static Id id(int i) {
        return new Id(1, i);
    }

    static Timestamp ts(int i) {
        return Timestamp.ofMicros(1_000 + i);
    }

    /**
     * Puts, some of them zero vectors, re-puts and removes {@code from} to {@code to}, the same for any seed of
     * {@code r}.
     */
    static void changes(HnswGraph g, Random r, int from, int to) {
        for (int i = from; i < to; i++) {
            int which = r.nextInt(Math.max(1, i / 2 + 1));
            float[] v = new float[DIMS];
            for (int d = 0; d < DIMS; d++) {
                v[d] = (float) r.nextGaussian() * (1 + r.nextInt(3));
            }
            if (r.nextInt(12) == 0) {
                v = new float[DIMS];                         // a zero vector: unlinked in cosine and l2_unit
            }
            if (i > 20 && r.nextInt(10) == 0) {
                g.remove(id(which), ts(i));
            } else {
                g.put(id(r.nextInt(10) < 7 ? i : which), Vec.float32(v), ts(i));
            }
        }
    }

    static byte[] save(HnswGraph g) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        assertTrue(g.save(new DataOutputStream(bytes)));
        return bytes.toByteArray();
    }

    static HnswGraph read(ScoreMode metric, byte[] bytes, Entropy entropy) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        HnswGraph g = HnswGraph.read(metric, DIMS, 6, 40, entropy, in);
        assertEquals(0, in.available(), "bytes left unread");
        return g;
    }

    @Test
    void aGraphReadBackIsTheSameAndStaysTheSame() throws IOException {
        for (ScoreMode metric : ScoreMode.values()) {
            Counted e = new Counted(7);
            HnswGraph g = new HnswGraph(metric, DIMS, 6, 40, e);
            changes(g, new Random(1), 0, 300);
            byte[] bytes = save(g);
            Counted again = new Counted(7);
            for (long d = 0; d < e.draws; d++) {
                again.nextLong();
            }
            HnswGraph h = read(metric, bytes, again);
            assertTrue(h.sameAs(g), metric + ": read back");
            assertEquals(g.size(), h.size());
            assertEquals(g.dead(), h.dead());
            assertTrue(Arrays.equals(bytes, save(h)), metric + ": written again, the same bytes");
            Random later = new Random(2);
            changes(g, later, 300, 500);
            changes(h, new Random(2), 300, 500);
            assertTrue(h.sameAs(g), metric + ": the same after the same changes");
            Vec q = Vec.float32(1, 0, 0, 0, 0, 0, 0, 1);
            assertEquals(g.search(q, 20, ts(450), x -> true), h.search(q, 20, ts(450), x -> true));
            boolean unit = metric == ScoreMode.COSINE || metric == ScoreMode.L2_UNIT;
            assertEquals(unit, !h.search(q, 20, ts(450), x -> true).unplaced().isEmpty(),
                    metric + ": zero vectors kept apart only where the metric cannot place them");
            assertEquals(g.visible(ts(250)).keySet(), h.visible(ts(250)).keySet());
        }
    }

    @Test
    void anEmptyGraphRoundTrips() throws IOException {
        HnswGraph g = new HnswGraph(ScoreMode.L2, DIMS, 6, 40, Entropy.seeded(1));
        HnswGraph h = read(ScoreMode.L2, save(g), Entropy.seeded(1));
        assertTrue(h.sameAs(g));
        assertEquals(0, h.search(Vec.float32(new float[DIMS]), 5, ts(0), x -> true).ids().size());
    }

    @Test
    void bytesOfAnotherDeclarationOrDamagedAreRefused() throws IOException {
        HnswGraph g = new HnswGraph(ScoreMode.COSINE, DIMS, 6, 40, Entropy.seeded(3));
        changes(g, new Random(3), 0, 120);
        byte[] bytes = save(g);
        assertThrows(IOException.class, () -> HnswGraph.read(ScoreMode.L2, DIMS, 6, 40, Entropy.seeded(3),
                new DataInputStream(new ByteArrayInputStream(bytes))), "another metric");
        assertThrows(IOException.class, () -> HnswGraph.read(ScoreMode.COSINE, DIMS, 8, 40, Entropy.seeded(3),
                new DataInputStream(new ByteArrayInputStream(bytes))), "another m");
        assertThrows(IOException.class, () -> HnswGraph.read(ScoreMode.COSINE, DIMS + 1, 6, 40, Entropy.seeded(3),
                new DataInputStream(new ByteArrayInputStream(bytes))), "other dimensions");
        byte[] format = bytes.clone();
        format[3] = 9;
        assertThrows(IOException.class, () -> read(ScoreMode.COSINE, format, Entropy.seeded(3)), "another format");
        for (int cut : new int[] {0, 3, 20, bytes.length / 2, bytes.length - 1}) {
            byte[] shorter = Arrays.copyOf(bytes, cut);
            assertThrows(IOException.class, () -> HnswGraph.read(ScoreMode.COSINE, DIMS, 6, 40, Entropy.seeded(3),
                    new DataInputStream(new ByteArrayInputStream(shorter))), "cut at " + cut);
        }
        // The last four bytes are the last node's last link: point it past the end.
        byte[] link = bytes.clone();
        link[link.length - 1] = (byte) 0x7f;
        link[link.length - 4] = (byte) 0x7f;
        assertThrows(IOException.class, () -> read(ScoreMode.COSINE, link, Entropy.seeded(3)), "a link out of range");
        assertFalse(Arrays.equals(bytes, link));
    }
}
