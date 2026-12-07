package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The row with this ID, in transaction {@code txn}: {@code Txn.get}. Answered with {@link Got}.
 */
@IntrabufMessage(name = "knowledge.wire.Get", compat = Compat.BACKWARD)
public record Get(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                  @Field(nonNull = true) byte[] rowId) {

    public static final Topic<Get> TOPIC = Topic.edge(Get.class);
}
