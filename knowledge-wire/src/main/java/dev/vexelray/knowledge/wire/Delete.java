package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Deletes the row with this ID: {@code Txn.delete}. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Delete", compat = Compat.BACKWARD)
public record Delete(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                     @Field(nonNull = true) byte[] rowId) {

    public static final Topic<Delete> TOPIC = Topic.edge(Delete.class);
}
