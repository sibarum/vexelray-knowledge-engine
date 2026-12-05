package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.entity.Hnsw;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;

/** The next model: eight int8 dimensions, with a dot index; the vector workload makes it the default. */
@Embedding(key = "product@v2", of = Product.class, from = "sku", type = ElementType.INT8, dims = 8,
           indexes = @Hnsw(metric = ScoreMode.DOT), state = EmbeddingState.BUILDING)
public interface ProductV2 {
}
