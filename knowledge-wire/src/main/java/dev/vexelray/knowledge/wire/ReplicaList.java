package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * The answer to {@link AskReplicas}: every replica, by number. The answer to {@link HandOver} has {@code next}, the one
 * that is to lead; it is 0 in any other.
 */
@IntrabufMessage(name = "knowledge.wire.ReplicaList", compat = Compat.FULL)
public record ReplicaList(@IdempotencyKey long id, @Field(nonNull = true) List<ReplicaSpec> replicas, int next) {

    public static final Topic<ReplicaList> TOPIC = Topic.edge(ReplicaList.class);
}
