package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.entity.Hnsw;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;

/** The first model: four float32 dimensions of a chunk's text, synchronous, with a cosine index. */
@Embedding(key = "doc@v1", of = Chunk.class, from = "text", type = ElementType.FLOAT32, dims = 4,
           indexes = @Hnsw(metric = ScoreMode.COSINE), threshold = 0.82)
public interface DocV1 {
}
