package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * An embedding space: {@code EmbeddingDef}, its element type as {@code ElementType.code()} and its state by name;
 * its threshold null where it has none.
 */
@IntrabufMessage(name = "knowledge.wire.SpaceSpec", compat = Compat.FULL)
public record SpaceSpec(String key, @Field(nonNull = true) List<String> tables,
                        @Field(nonNull = true) List<String> sources,
                        int type, int dims, boolean synchronous, @Field(nonNull = true) List<VectorIndexSpec> indexes,
                        Double threshold, String state) {
}
