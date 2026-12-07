package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The definition asked for, or all null if there is none.
 */
@IntrabufMessage(name = "knowledge.wire.Described", compat = Compat.FULL)
public record Described(@IdempotencyKey long id, TableSpec table, GraphSpec graph, SpaceSpec space) {

    public static final Topic<Described> TOPIC = Topic.edge(Described.class);
}
