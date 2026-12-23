package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Asks the leader to hand its lead over to replica {@code to}, or with 0 to the one furthest along, which needs
 * {@code ADMIN} (slice 7). Answered with a {@link ReplicaList}, whose {@code next} is the one that is to lead.
 */
@IntrabufMessage(name = "knowledge.wire.HandOver", compat = Compat.BACKWARD)
public record HandOver(@IdempotencyKey long id, @Deadline long within, int to) {

    public static final Topic<HandOver> TOPIC = Topic.edge(HandOver.class);
}
