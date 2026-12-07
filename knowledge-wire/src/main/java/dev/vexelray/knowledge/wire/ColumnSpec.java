package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A column of a table: {@code ColumnDef}, its type as {@code ColumnType.code()}.
 */
@IntrabufMessage(name = "knowledge.wire.ColumnSpec", compat = Compat.FULL)
public record ColumnSpec(String name, int type, boolean notNull) {
}
