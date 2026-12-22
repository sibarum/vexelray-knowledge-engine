package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Asks for at most {@code n} entities to embed in the asynchronous version {@code space} ({@code Engine.take}, slice 6).
 * Answered with {@link WorkList}.
 */
@IntrabufMessage(name = "knowledge.wire.TakeWork", compat = Compat.BACKWARD)
public record TakeWork(@IdempotencyKey long id, @Deadline long within, String space, int n) {

    public static final Topic<TakeWork> TOPIC = Topic.edge(TakeWork.class);
}
