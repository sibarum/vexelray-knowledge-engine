package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * Begins transaction {@code txn}, numbered by the client in its session: {@code TxnOptions}, its isolation by name,
 * and the read-your-writes floor (C-7), the highest commit timestamp the client has seen, which the snapshot is at or
 * above. A {@code priority} one names what it claims, and one may name the embedding version it waits for,
 * {@code covering}, or null (slice 6). Answered with {@link Began}.
 */
@IntrabufMessage(name = "knowledge.wire.Begin", compat = Compat.BACKWARD)
public record Begin(@IdempotencyKey long id, @Deadline long within, long txn, String isolation, Stamp floor,
                    Stamp trustedSnapshot,
                    boolean trusted, boolean priority, @Field(nonNull = true) List<ClaimSpec> claims,
                    String covering) {

    public static final Topic<Begin> TOPIC = Topic.edge(Begin.class);
}
