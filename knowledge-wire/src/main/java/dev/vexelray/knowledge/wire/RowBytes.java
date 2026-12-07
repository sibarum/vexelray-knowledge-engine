package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A row: its values in the row codec, with the type of each column, one code a byte ({@code ColumnType.code()}),
 * so it decodes without the catalog and a server checks it against the catalog's types before trusting it.
 */
@IntrabufMessage(name = "knowledge.wire.RowBytes", compat = Compat.FULL)
public record RowBytes(@Field(nonNull = true) byte[] types, @Field(nonNull = true) byte[] row) {
}
