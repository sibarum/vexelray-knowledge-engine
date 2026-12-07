package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A definition now, by name: a {@code table}, {@code graph} or {@code embedding} (its kind); or, of kind
 * {@code classifier}, the table whose rows' IDs carry the classifier the name gives in decimal, which is how a client
 * holding only an entity's ID finds its table; or, of kind {@code index}, the table that holds the index named.
 * Answered with {@link Described}.
 */
@IntrabufMessage(name = "knowledge.wire.Describe", compat = Compat.BACKWARD)
public record Describe(@IdempotencyKey long id, @Deadline long within, String kind, String name) {

    public static final Topic<Describe> TOPIC = Topic.edge(Describe.class);
}
