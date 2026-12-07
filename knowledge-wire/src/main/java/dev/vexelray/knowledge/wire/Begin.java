package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Begins transaction {@code txn}, numbered by the client in its session: {@code TxnOptions}, its isolation by name,
 * and the read-your-writes floor (C-7), the highest commit timestamp the client has seen, which the snapshot is at or
 * above. Answered with {@link Began}.
 */
@IntrabufMessage(name = "knowledge.wire.Begin", compat = Compat.BACKWARD)
public record Begin(@IdempotencyKey long id, @Deadline long within, long txn, String isolation, Stamp floor,
                    Stamp trustedSnapshot,
                    boolean trusted, boolean priority) {

    public static final Topic<Begin> TOPIC = Topic.edge(Begin.class);
}
