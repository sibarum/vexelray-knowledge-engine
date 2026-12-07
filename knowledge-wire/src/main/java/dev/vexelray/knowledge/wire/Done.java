package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A request that answers nothing was done.
 */
@IntrabufMessage(name = "knowledge.wire.Done", compat = Compat.FULL)
public record Done(@IdempotencyKey long id) {

    public static final Topic<Done> TOPIC = Topic.edge(Done.class);
}
