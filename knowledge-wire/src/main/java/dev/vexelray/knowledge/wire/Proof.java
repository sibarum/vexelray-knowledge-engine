package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The client's proof (M6 plan A-8): SCRAM's {@code client-final-message}, for the {@link Challenge} its session was
 * given. Answered with {@link Welcome}, or refused with only "authentication failed", whatever the cause.
 */
@IntrabufMessage(name = "knowledge.wire.Proof", compat = Compat.BACKWARD)
public record Proof(@IdempotencyKey long id, @Deadline long within, @Field(nonNull = true) String last) {

    public static final Topic<Proof> TOPIC = Topic.edge(Proof.class);
}
