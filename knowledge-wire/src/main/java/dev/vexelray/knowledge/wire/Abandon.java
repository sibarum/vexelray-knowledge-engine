package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Abandons transaction {@code txn}: {@code Txn.close} before commit. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Abandon", compat = Compat.BACKWARD)
public record Abandon(@IdempotencyKey long id, @Deadline long within, long txn) {

    public static final Topic<Abandon> TOPIC = Topic.edge(Abandon.class);
}
