package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Opens cursor {@code cursor} over the table's rows under an entity: {@code Txn.scanUnder}. Answered with its
 * first {@link Page}.
 */
@IntrabufMessage(name = "knowledge.wire.ScanUnder", compat = Compat.BACKWARD)
public record ScanUnder(@IdempotencyKey long id, @Deadline long within, long txn, long cursor, int page, String table,
                        @Field(nonNull = true) byte[] ancestor) {

    public static final Topic<ScanUnder> TOPIC = Topic.edge(ScanUnder.class);
}
