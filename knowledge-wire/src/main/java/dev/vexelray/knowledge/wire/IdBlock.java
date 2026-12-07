package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * A block of new IDs for rows of {@code table}, each 12 bytes.
 */
@IntrabufMessage(name = "knowledge.wire.IdBlock", compat = Compat.FULL)
public record IdBlock(@IdempotencyKey long id, String table,
                      @Field(nonNull = true) List<byte[]> ids) {

    public static final Topic<IdBlock> TOPIC = Topic.edge(IdBlock.class);
}
