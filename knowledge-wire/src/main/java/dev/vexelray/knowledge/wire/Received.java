package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * Which replies the client has had (slice 7 plan §6.6), so that the server need not keep them for a link that drops:
 * those of every request numbered below {@code below}, and of each in {@code more}. Not answered. It is sent every so
 * often, not after each reply.
 */
@IntrabufMessage(name = "knowledge.wire.Received", compat = Compat.BACKWARD)
public record Received(@IdempotencyKey long id, @Deadline long within, long below,
                       @Field(nonNull = true) List<Long> more) {

    public static final Topic<Received> TOPIC = Topic.edge(Received.class);
}
