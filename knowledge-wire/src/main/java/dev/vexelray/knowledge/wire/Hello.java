package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A session's first request (M6 plan A-8): the mechanism, {@code SCRAM-SHA-256} for a password, {@code TOKEN-SHA-256}
 * for a token, or {@code OWNER} for the built-in owner over an in-VM link (A-12), and the mechanism's first message,
 * SCRAM's {@code client-first-message}, which names the role or the token's id and carries the client's nonce; empty
 * for {@code OWNER}. Answered with {@link Challenge}, or for {@code OWNER} with {@link Welcome}, or refused. Nothing
 * else is heard from a session until it has logged in.
 */
@IntrabufMessage(name = "knowledge.wire.Hello", compat = Compat.BACKWARD)
public record Hello(@IdempotencyKey long id, @Deadline long within, @Field(nonNull = true) String mechanism,
                    @Field(nonNull = true) String first) {

    public static final Topic<Hello> TOPIC = Topic.edge(Hello.class);
}
