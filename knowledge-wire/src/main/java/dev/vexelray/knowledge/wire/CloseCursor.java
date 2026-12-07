package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Closes a cursor and releases what the server holds for it. Answered with {@link Done}.
 */
@IntrabufMessage(name = "knowledge.wire.CloseCursor", compat = Compat.BACKWARD)
public record CloseCursor(@IdempotencyKey long id, @Deadline long within, long cursor) {

    public static final Topic<CloseCursor> TOPIC = Topic.edge(CloseCursor.class);
}
