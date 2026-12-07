package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A vector: its element type as {@code ElementType.code()}, its dimensions, and {@code Vec.encoded()}.
 */
@IntrabufMessage(name = "knowledge.wire.VecSpec", compat = Compat.FULL)
public record VecSpec(int type, int dims, @Field(nonNull = true) byte[] bytes) {
}
