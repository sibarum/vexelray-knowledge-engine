package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Slice 4 plan §7.2 and architecture.md §17 Q25: a space's {@code $embedding} row, format 2, round-trips with vector
 * indexes of any kind and their parameters; a format 1 row, which held only HNSW indexes, is still read; a row of
 * another format, or with bytes after it, is refused.
 */
final class EmbeddingCatalogTest {

    @Test
    void spacesRoundTripInFormat2() throws Exception {
        for (EmbeddingDef e : List.of(
                new EmbeddingDef("doc@v1", List.of("chunk"), List.of("text"), ElementType.FLOAT32, 384, true,
                        List.of(EmbeddingDef.Hnsw.of(ScoreMode.COSINE), EmbeddingDef.Hnsw.of(ScoreMode.DOT, 8, 40),
                                new EmbeddingDef.VectorIndex("mediant", ScoreMode.L2, Map.of("depth", "24",
                                        "pairs", "pca"))),
                        0.82, EmbeddingState.DEFAULT),
                new EmbeddingDef("meta@2024_06", List.of("doc", "cites"), List.of(), ElementType.INT8, 4096, false,
                        List.of(), null, EmbeddingState.BUILDING),
                new EmbeddingDef("x@v", List.of("t"), List.of("a", "b"), ElementType.FLOAT16, 1, false, List.of(),
                        -0.0, EmbeddingState.RETIRED))) {
            byte[] row = Catalog.encodeEmbedding(e);
            assertEquals(2, row[0]);
            EmbeddingDef back = Catalog.decodeEmbedding(row);
            assertEquals(e, back);
            assertEquals(Double.doubleToRawLongBits(e.threshold() == null ? 0 : e.threshold()),
                    Double.doubleToRawLongBits(back.threshold() == null ? 0 : back.threshold()), "the threshold's bits");
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    /** A format 1 row, as slice 4's first steps wrote it: each index its metric, m and efConstruction. */
    @Test
    void aFormat1RowIsReadAsHnsw() throws Exception {
        ByteWriter out = new ByteWriter();
        Varint.write(out, 1);
        text(out, "doc@v1");
        Varint.write(out, 1);
        text(out, "chunk");
        Varint.write(out, 0);
        Varint.write(out, ElementType.FLOAT32.code());
        Varint.write(out, 4);
        Varint.write(out, 1);
        Varint.write(out, 2);
        text(out, "COSINE");
        Varint.write(out, 16);
        Varint.write(out, 200);
        text(out, "DOT");
        Varint.write(out, 8);
        Varint.write(out, 40);
        Varint.write(out, 0);
        text(out, "ACTIVE");
        assertEquals(new EmbeddingDef("doc@v1", List.of("chunk"), List.of(), ElementType.FLOAT32, 4, true,
                List.of(EmbeddingDef.Hnsw.of(ScoreMode.COSINE), EmbeddingDef.Hnsw.of(ScoreMode.DOT, 8, 40)), null,
                EmbeddingState.ACTIVE), Catalog.decodeEmbedding(out.toByteArray()));
    }

    @Test
    void otherFormatsAndTrailingBytesAreRefused() {
        byte[] row = Catalog.encodeEmbedding(new EmbeddingDef("doc@v1", List.of("chunk"), List.of(),
                ElementType.FLOAT32, 4, true, List.of(EmbeddingDef.Hnsw.of(ScoreMode.L2)), null,
                EmbeddingState.ACTIVE));
        byte[] three = row.clone();
        three[0] = 3;
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(three));
        byte[] longer = Arrays.copyOf(row, row.length + 1);
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(longer));
        byte[] shorter = Arrays.copyOf(row, row.length - 1);
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(shorter));
    }
}
