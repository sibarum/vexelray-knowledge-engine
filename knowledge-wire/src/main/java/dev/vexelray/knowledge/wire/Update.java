package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Writes the row with this ID: {@code Txn.update}. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Update", compat = Compat.BACKWARD)
public record Update(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                     @Field(nonNull = true) byte[] rowId, RowBytes row) {

    public static final Topic<Update> TOPIC = Topic.edge(Update.class);
}
