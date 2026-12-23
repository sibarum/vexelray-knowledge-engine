package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** Asks how the shard's replicas stand, which needs {@code ADMIN} (slice 7). Answered with {@link ReplicaList}. */
@IntrabufMessage(name = "knowledge.wire.AskReplicas", compat = Compat.BACKWARD)
public record AskReplicas(@IdempotencyKey long id, @Deadline long within) {

    public static final Topic<AskReplicas> TOPIC = Topic.edge(AskReplicas.class);
}
