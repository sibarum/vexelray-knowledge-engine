package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * How a micro-commit ended, by its idempotency key.
 */
@IntrabufMessage(name = "knowledge.wire.Streamed", compat = Compat.FULL)
public record Streamed(@IdempotencyKey long id, @Field(nonNull = true) byte[] key, OutcomeSpec outcome) {

    public static final Topic<Streamed> TOPIC = Topic.edge(Streamed.class);
}
