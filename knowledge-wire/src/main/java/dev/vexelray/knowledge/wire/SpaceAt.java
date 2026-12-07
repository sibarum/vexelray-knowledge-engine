package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * An embedding space at the transaction's snapshot, by key or base name: {@code Txn.embedding}. Answered with
 * {@link Described}.
 */
@IntrabufMessage(name = "knowledge.wire.SpaceAt", compat = Compat.BACKWARD)
public record SpaceAt(@IdempotencyKey long id, @Deadline long within, long txn, String name) {

    public static final Topic<SpaceAt> TOPIC = Topic.edge(SpaceAt.class);
}
