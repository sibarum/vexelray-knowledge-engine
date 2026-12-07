package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Commits transaction {@code txn}: {@code CommitOptions}. Every commit has an idempotency key, the caller's or
 * one the client made (C-6), so a resend after a lost link is answered with the first outcome. Answered with
 * {@link Ended}.
 */
@IntrabufMessage(name = "knowledge.wire.Commit", compat = Compat.BACKWARD)
public record Commit(@IdempotencyKey long id, @Deadline long within, long txn, @Field(nonNull = true) byte[] key,
                     Stamp stamp, boolean async) {

    public static final Topic<Commit> TOPIC = Topic.edge(Commit.class);
}
