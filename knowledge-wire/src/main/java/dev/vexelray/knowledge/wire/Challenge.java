package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The server's answer to a {@link Hello} (M6 plan A-8): SCRAM's {@code server-first-message}, with the nonce made
 * longer by the server's half, the salt and the iteration count.
 */
@IntrabufMessage(name = "knowledge.wire.Challenge", compat = Compat.FULL)
public record Challenge(@IdempotencyKey long id, @Field(nonNull = true) String serverFirst) {

    public static final Topic<Challenge> TOPIC = Topic.edge(Challenge.class);
}
