package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The plan the server would run for a query: {@code Txn.explain}. Answered with {@link Planned}.
 */
@IntrabufMessage(name = "knowledge.wire.Explain", compat = Compat.BACKWARD)
public record Explain(@IdempotencyKey long id, @Deadline long within, long txn, @Field(nonNull = true) byte[] ir) {

    public static final Topic<Explain> TOPIC = Topic.edge(Explain.class);
}
