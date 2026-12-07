package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The snapshot transaction {@code txn} reads at: {@code Txn.snapshot}, which under {@code READ_COMMITTED} is the latest
 * statement's and so only the server knows. Answered with {@link Began}.
 */
@IntrabufMessage(name = "knowledge.wire.Snapshot", compat = Compat.BACKWARD)
public record Snapshot(@IdempotencyKey long id, @Deadline long within, long txn) {

    public static final Topic<Snapshot> TOPIC = Topic.edge(Snapshot.class);
}
