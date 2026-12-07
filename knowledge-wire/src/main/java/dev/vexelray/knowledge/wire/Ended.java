package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * How a commit, a schema change or a registration ended.
 */
@IntrabufMessage(name = "knowledge.wire.Ended", compat = Compat.FULL)
public record Ended(@IdempotencyKey long id, OutcomeSpec outcome) {

    public static final Topic<Ended> TOPIC = Topic.edge(Ended.class);
}
