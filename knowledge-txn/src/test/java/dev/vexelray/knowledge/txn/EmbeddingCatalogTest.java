package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Slice 4 plan §7.2: a space's {@code $embedding} row, format 1, round-trips, and a row of another format is refused. */
final class EmbeddingCatalogTest {

    @Test
    void spacesRoundTripInFormat1() throws Exception {
        for (EmbeddingDef e : List.of(
                new EmbeddingDef("doc@v1", List.of("chunk"), List.of("text"), ElementType.FLOAT32, 384, true,
                        List.of(EmbeddingDef.Hnsw.of(ScoreMode.COSINE), new EmbeddingDef.Hnsw(ScoreMode.DOT, 8, 40)),
                        0.82, EmbeddingState.DEFAULT),
                new EmbeddingDef("meta@2024_06", List.of("doc", "cites"), List.of(), ElementType.INT8, 4096, false,
                        List.of(), null, EmbeddingState.BUILDING),
                new EmbeddingDef("x@v", List.of("t"), List.of("a", "b"), ElementType.FLOAT16, 1, false, List.of(),
                        -0.0, EmbeddingState.RETIRED))) {
            EmbeddingDef back = Catalog.decodeEmbedding(Catalog.encodeEmbedding(e));
            assertEquals(e, back);
            assertEquals(Double.doubleToRawLongBits(e.threshold() == null ? 0 : e.threshold()),
                    Double.doubleToRawLongBits(back.threshold() == null ? 0 : back.threshold()), "the threshold's bits");
        }
    }

    @Test
    void otherFormatsAndTrailingBytesAreRefused() {
        byte[] row = Catalog.encodeEmbedding(new EmbeddingDef("doc@v1", List.of("chunk"), List.of(),
                ElementType.FLOAT32, 4, true, List.of(), null, EmbeddingState.ACTIVE));
        assertEquals(1, row[0]);
        byte[] two = row.clone();
        two[0] = 2;
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(two));
        byte[] longer = Arrays.copyOf(row, row.length + 1);
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(longer));
        byte[] shorter = Arrays.copyOf(row, row.length - 1);
        assertThrows(StoreCorruptedException.class, () -> Catalog.decodeEmbedding(shorter));
    }
}
