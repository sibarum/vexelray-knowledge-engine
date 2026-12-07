package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * One micro-commit (C-10): a whole write set at a snapshot, with its idempotency key. Not waited for; answered
 * with {@link Streamed}, in completion order.
 */
@IntrabufMessage(name = "knowledge.wire.Stream", compat = Compat.BACKWARD)
public record Stream(@IdempotencyKey long id, @Deadline long within, @Field(nonNull = true) byte[] key, Stamp snapshot,
                     @Field(nonNull = true) List<WriteSpec> writes) {

    public static final Topic<Stream> TOPIC = Topic.edge(Stream.class);
}
