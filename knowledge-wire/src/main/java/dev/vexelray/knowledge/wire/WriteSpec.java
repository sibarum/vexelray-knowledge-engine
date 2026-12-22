package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * One write of a micro-commit: the row with this ID in {@code table}, or its {@code vector}, or its deletion where both
 * are null.
 */
@IntrabufMessage(name = "knowledge.wire.WriteSpec", compat = Compat.FULL)
public record WriteSpec(String table, @Field(nonNull = true) byte[] rowId, RowBytes row, VectorSpec vector) {
}
