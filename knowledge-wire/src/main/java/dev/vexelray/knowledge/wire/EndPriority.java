package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Ends the priority transaction {@code priority}, by its number in {@link PriorityList}, which needs {@code ADMIN}
 * (slice 6). Answered with a {@link PriorityList}, whose {@code ended} says whether this ended it.
 */
@IntrabufMessage(name = "knowledge.wire.EndPriority", compat = Compat.BACKWARD)
public record EndPriority(@IdempotencyKey long id, @Deadline long within, long priority) {

    public static final Topic<EndPriority> TOPIC = Topic.edge(EndPriority.class);
}
