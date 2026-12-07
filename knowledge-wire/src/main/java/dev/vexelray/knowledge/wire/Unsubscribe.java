package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Ends feed {@code feed}. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.Unsubscribe", compat = Compat.BACKWARD)
public record Unsubscribe(@IdempotencyKey long id, @Deadline long within, long feed) {

    public static final Topic<Unsubscribe> TOPIC = Topic.edge(Unsubscribe.class);
}
