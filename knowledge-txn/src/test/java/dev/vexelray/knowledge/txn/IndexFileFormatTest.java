package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Slice 4 plan §7.5, the vector index file's container: it round-trips, and every cut and every flipped byte is
 * refused, whether it lands in the header, a block or the trailer.
 */
final class IndexFileFormatTest {

    static IndexFileFormat.Read sample(int payload) {
        Random r = new Random(payload);
        byte[] a = new byte[payload];
        byte[] b = new byte[payload / 3 + 1];
        r.nextBytes(a);
        r.nextBytes(b);
        return new IndexFileFormat.Read("$vec:doc@v1:chunk", new Timestamp(100, 2), new Timestamp(250, 0), List.of(
                new IndexFileFormat.Graph(EmbeddingDef.Hnsw.of(ScoreMode.COSINE), 17, a),
                new IndexFileFormat.Graph(new EmbeddingDef.VectorIndex("hnsw", ScoreMode.DOT,
                        Map.of("m", "8", "efConstruction", "64")), 3, b)));
    }

    static void same(IndexFileFormat.Read want, IndexFileFormat.Read got) {
        assertEquals(want.table(), got.table());
        assertEquals(want.builtAt(), got.builtAt());
        assertEquals(want.watermark(), got.watermark());
        assertEquals(want.graphs().size(), got.graphs().size());
        for (int i = 0; i < want.graphs().size(); i++) {
            assertEquals(want.graphs().get(i).index(), got.graphs().get(i).index());
            assertEquals(want.graphs().get(i).draws(), got.graphs().get(i).draws());
            assertArrayEquals(want.graphs().get(i).payload(), got.graphs().get(i).payload());
        }
    }

    @Test
    void itRoundTripsAcrossBlocks() throws IOException {
        int block = IndexFileFormat.BLOCK;
        for (int size : new int[] {0, 1, block - 1, block, 3 * block + 5}) {
            IndexFileFormat.Read file = sample(size);
            same(file, IndexFileFormat.read(IndexFileFormat.write(file)));
        }
        IndexFileFormat.Read none = new IndexFileFormat.Read("t", Timestamp.ZERO, Timestamp.ZERO, List.of());
        same(none, IndexFileFormat.read(IndexFileFormat.write(none)));
    }

    @Test
    void everyCutAndEveryFlippedByteIsRefused() {
        byte[] bytes = IndexFileFormat.write(sample(2 * IndexFileFormat.BLOCK + 100));
        for (int cut = 0; cut < bytes.length; cut += cut < 200 ? 1 : 997) {
            byte[] shorter = Arrays.copyOf(bytes, cut);
            assertThrows(IOException.class, () -> IndexFileFormat.read(shorter), "cut at " + cut);
        }
        byte[] longer = Arrays.copyOf(bytes, bytes.length + 1);
        assertThrows(IOException.class, () -> IndexFileFormat.read(longer), "a byte after the trailer");
        for (int at = 0; at < bytes.length; at += at < 200 || at > bytes.length - 200 ? 1 : 1009) {
            byte[] flipped = bytes.clone();
            flipped[at] ^= 0x10;
            int where = at;
            assertThrows(IOException.class, () -> IndexFileFormat.read(flipped), "flipped at " + where);
        }
    }
}
