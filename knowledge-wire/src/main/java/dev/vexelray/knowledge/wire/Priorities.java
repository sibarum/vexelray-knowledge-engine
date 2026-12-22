package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** Asks which priority transactions are open, which needs {@code ADMIN} (slice 6). Answered with {@link PriorityList}. */
@IntrabufMessage(name = "knowledge.wire.Priorities", compat = Compat.BACKWARD)
public record Priorities(@IdempotencyKey long id, @Deadline long within) {

    public static final Topic<Priorities> TOPIC = Topic.edge(Priorities.class);
}
