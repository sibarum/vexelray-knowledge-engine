package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * An entity to embed: {@code EmbedWork}, its sources' values in the order the version declares them, and the token its
 * vector goes back with.
 */
@IntrabufMessage(name = "knowledge.wire.WorkSpec", compat = Compat.FULL)
public record WorkSpec(String table, @Field(nonNull = true) byte[] rowId, RowBytes sources, long token) {
}
