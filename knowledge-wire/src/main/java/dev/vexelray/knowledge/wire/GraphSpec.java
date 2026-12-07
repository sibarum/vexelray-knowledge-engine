package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A graph: {@code GraphDef}.
 */
@IntrabufMessage(name = "knowledge.wire.GraphSpec", compat = Compat.FULL)
public record GraphSpec(String name, @Field(nonNull = true) List<String> nodes,
                        @Field(nonNull = true) List<LabelSpec> labels) {
}
