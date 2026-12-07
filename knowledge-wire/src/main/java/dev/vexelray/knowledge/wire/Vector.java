package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A row's vector in a space: {@code Txn.vector}. Answered with {@link VectorFound}.
 */
@IntrabufMessage(name = "knowledge.wire.Vector", compat = Compat.BACKWARD)
public record Vector(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                     @Field(nonNull = true) byte[] rowId, String key) {

    public static final Topic<Vector> TOPIC = Topic.edge(Vector.class);
}
