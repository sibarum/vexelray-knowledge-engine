package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The ID of the row inserted.
 */
@IntrabufMessage(name = "knowledge.wire.Inserted", compat = Compat.FULL)
public record Inserted(@IdempotencyKey long id, @Field(nonNull = true) byte[] rowId) {

    public static final Topic<Inserted> TOPIC = Topic.edge(Inserted.class);
}
