package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * One change in a feed: the row with this ID in {@code table} after the commit, or null where it was deleted.
 */
@IntrabufMessage(name = "knowledge.wire.ChangeSpec", compat = Compat.FULL)
public record ChangeSpec(String table, @Field(nonNull = true) byte[] rowId, RowBytes row) {
}
