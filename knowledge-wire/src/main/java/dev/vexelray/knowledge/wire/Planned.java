package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The plan a query would run.
 */
@IntrabufMessage(name = "knowledge.wire.Planned", compat = Compat.FULL)
public record Planned(@IdempotencyKey long id, PlanSpec plan) {

    public static final Topic<Planned> TOPIC = Topic.edge(Planned.class);
}
