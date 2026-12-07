package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A vector index of a space: {@code EmbeddingDef.VectorIndex}, its metric by {@code ScoreMode}'s name.
 */
@IntrabufMessage(name = "knowledge.wire.VectorIndexSpec", compat = Compat.FULL)
public record VectorIndexSpec(String kind, String metric, @Field(nonNull = true) java.util.Map<String, String> params) {
}
