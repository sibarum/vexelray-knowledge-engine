package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A definition now, by name: a {@code table}, {@code graph} or {@code embedding} (its kind). Answered with
 * {@link Described}.
 */
@IntrabufMessage(name = "knowledge.wire.Describe", compat = Compat.BACKWARD)
public record Describe(@IdempotencyKey long id, @Deadline long within, String kind, String name) {

    public static final Topic<Describe> TOPIC = Topic.edge(Describe.class);
}
