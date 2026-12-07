package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Inserts a row: {@code Txn.insert}, with the ID the client took from its block, or null for the server to
 * allocate one (C-11). Answered with {@link Inserted}.
 */
@IntrabufMessage(name = "knowledge.wire.Insert", compat = Compat.BACKWARD)
public record Insert(@IdempotencyKey long id, @Deadline long within, long txn, String table, byte[] rowId,
                     RowBytes row) {

    public static final Topic<Insert> TOPIC = Topic.edge(Insert.class);
}
