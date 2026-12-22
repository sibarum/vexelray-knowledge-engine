package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * The answer to {@link Priorities}: those open, the first to begin first. The answer to {@link EndPriority} is one with
 * none listed, and whether it was {@code ended}: false if it was not open, or was committing.
 */
@IntrabufMessage(name = "knowledge.wire.PriorityList", compat = Compat.FULL)
public record PriorityList(@IdempotencyKey long id, @Field(nonNull = true) List<PrioritySpec> open, boolean ended) {

    public static final Topic<PriorityList> TOPIC = Topic.edge(PriorityList.class);
}
