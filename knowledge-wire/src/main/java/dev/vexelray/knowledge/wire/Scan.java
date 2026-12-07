package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Opens cursor {@code cursor}, numbered by the client, over every row of the table: {@code Txn.scan}. Answered with
 * its first {@link Page} of at most {@code page} rows.
 */
@IntrabufMessage(name = "knowledge.wire.Scan", compat = Compat.BACKWARD)
public record Scan(@IdempotencyKey long id, @Deadline long within, long txn, long cursor, int page, String table) {

    public static final Topic<Scan> TOPIC = Topic.edge(Scan.class);
}
