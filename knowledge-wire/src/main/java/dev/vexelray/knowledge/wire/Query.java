package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Runs a query given as plan IR ({@code IrCodec}) as cursor {@code cursor}: {@code Txn.query}. Answered with its
 * first {@link Page}, which carries the columns and their types.
 */
@IntrabufMessage(name = "knowledge.wire.Query", compat = Compat.BACKWARD)
public record Query(@IdempotencyKey long id, @Deadline long within, long txn, long cursor, int page,
                    @Field(nonNull = true) byte[] ir) {

    public static final Topic<Query> TOPIC = Topic.edge(Query.class);
}
