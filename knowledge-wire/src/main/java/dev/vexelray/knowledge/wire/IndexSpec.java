package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A secondary index: {@code IndexDef}.
 */
@IntrabufMessage(name = "knowledge.wire.IndexSpec", compat = Compat.FULL)
public record IndexSpec(String name, @Field(nonNull = true) List<String> columns, boolean unique) {
}
