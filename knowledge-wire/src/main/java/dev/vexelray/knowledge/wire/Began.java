package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Transaction begun, at this snapshot.
 */
@IntrabufMessage(name = "knowledge.wire.Began", compat = Compat.FULL)
public record Began(@IdempotencyKey long id, Stamp snapshot) {

    public static final Topic<Began> TOPIC = Topic.edge(Began.class);
}
