package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The client closes (slice 7 plan §6.6): its session ends now, with what is open in it, and is not kept as one whose
 * link dropped is. Answered with {@link Done}, after which the session answers nothing.
 */
@IntrabufMessage(name = "knowledge.wire.Leave", compat = Compat.BACKWARD)
public record Leave(@IdempotencyKey long id, @Deadline long within) {

    public static final Topic<Leave> TOPIC = Topic.edge(Leave.class);
}
