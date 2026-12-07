package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Moves an entity of a hierarchical type, and its subtree, under a new parent: {@code Txn.reparent}. By IDs alone, so
 * the server needs no codec. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Reparent", compat = Compat.BACKWARD)
public record Reparent(@IdempotencyKey long id, @Deadline long within, long txn, @Field(nonNull = true) byte[] rowId,
                       @Field(nonNull = true) byte[] parent) {

    public static final Topic<Reparent> TOPIC = Topic.edge(Reparent.class);
}
