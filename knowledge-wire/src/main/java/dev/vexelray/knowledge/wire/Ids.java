package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A block of {@code count} new IDs for rows of {@code table} (C-11), consumed or abandoned, never returned.
 * Answered with {@link IdBlock}.
 */
@IntrabufMessage(name = "knowledge.wire.Ids", compat = Compat.BACKWARD)
public record Ids(@IdempotencyKey long id, @Deadline long within, String table, int count) {

    public static final Topic<Ids> TOPIC = Topic.edge(Ids.class);
}
