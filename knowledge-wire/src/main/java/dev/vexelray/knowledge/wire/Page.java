package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * A page of cursor {@code cursor}: rows with their IDs, in order; {@code last} if the cursor is done and released.
 * A query's first page also carries its output columns and their types (one code a byte), and its last the rows
 * fetched with it and its audit. A page holds at most the rows asked for and stops once past
 * {@link Wire#PAGE_BYTES} (G4).
 */
@IntrabufMessage(name = "knowledge.wire.Page", compat = Compat.FULL)
public record Page(@IdempotencyKey long id, long cursor, @Field(nonNull = true) List<RowBytes> rows,
                   @Field(nonNull = true) List<byte[]> ids, boolean last, @Field(nonNull = true) List<String> columns,
                   byte[] types, @Field(nonNull = true) List<byte[]> fetchedIds,
                   @Field(nonNull = true) List<RowBytes> fetchedRows, AuditSpec audit) {

    public static final Topic<Page> TOPIC = Topic.edge(Page.class);
}
