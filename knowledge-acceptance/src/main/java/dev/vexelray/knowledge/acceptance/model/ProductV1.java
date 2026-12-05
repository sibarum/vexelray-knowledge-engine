package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.entity.Hnsw;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;

/**
 * A product's first model: eight float32 dimensions of its SKU, synchronous once active, with a cosine and an L2
 * index. Declared building, so the entity workload's products need no vectors; the vector workload promotes it.
 */
@Embedding(key = "product@v1", of = Product.class, from = "sku", type = ElementType.FLOAT32, dims = 8,
           indexes = {@Hnsw(metric = ScoreMode.COSINE), @Hnsw(metric = ScoreMode.L2)},
           state = EmbeddingState.BUILDING)
public interface ProductV1 {
}
