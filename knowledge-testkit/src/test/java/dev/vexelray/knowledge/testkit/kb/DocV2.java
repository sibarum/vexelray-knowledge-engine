package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.entity.Hnsw;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;

/** The next model, being built: eight int8 dimensions, with two indexes. */
@Embedding(key = "doc@v2", of = Chunk.class, from = {"text", "seq"}, type = ElementType.INT8, dims = 8,
           indexes = {@Hnsw(metric = ScoreMode.COSINE, m = 8, efConstruction = 64), @Hnsw(metric = ScoreMode.DOT)},
           state = EmbeddingState.BUILDING)
public interface DocV2 {
}
