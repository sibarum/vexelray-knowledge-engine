package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Writes a row's vector in a space: {@code Txn.embed}. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Embed", compat = Compat.BACKWARD)
public record Embed(@IdempotencyKey long id, @Deadline long within, long txn, String table,
                    @Field(nonNull = true) byte[] rowId, String key, VecSpec vec, String instruction) {

    public static final Topic<Embed> TOPIC = Topic.edge(Embed.class);
}
