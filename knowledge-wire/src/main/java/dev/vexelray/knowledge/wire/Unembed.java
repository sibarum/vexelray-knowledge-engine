package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Removes a row's vector in a space: {@code Txn.unembed}. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Unembed", compat = Compat.BACKWARD)
public record Unembed(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                      @Field(nonNull = true) byte[] rowId, String key) {

    public static final Topic<Unembed> TOPIC = Topic.edge(Unembed.class);
}
