package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The row asked for, or null if there is none.
 */
@IntrabufMessage(name = "knowledge.wire.Got", compat = Compat.FULL)
public record Got(@IdempotencyKey long id, RowBytes row) {

    public static final Topic<Got> TOPIC = Topic.edge(Got.class);
}
