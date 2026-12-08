package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The resend of a commit whose outcome a lost link took (C-6), by its idempotency {@code key}: answered with
 * {@link Ended} carrying the first outcome under the key, or refused as {@link Specs#NOT_APPLIED} when nothing was
 * decided under it. Either answer is final: a key settled as not applied is decided so, and a commit sent under it
 * before the link was lost, and still on its way, is answered as its duplicate and applies nothing.
 */
@IntrabufMessage(name = "knowledge.wire.Settle", compat = Compat.BACKWARD)
public record Settle(@IdempotencyKey long id, @Deadline long within, @Field(nonNull = true) byte[] key) {

    public static final Topic<Settle> TOPIC = Topic.edge(Settle.class);
}
