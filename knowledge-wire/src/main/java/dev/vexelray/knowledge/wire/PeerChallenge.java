package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The answer to {@link PeerHello}: the same of the other replica, and its proof that it has the key the replicas share.
 * Answered with {@link PeerProof}.
 */
@IntrabufMessage(name = "knowledge.wire.PeerChallenge", compat = Compat.FULL)
public record PeerChallenge(@IdempotencyKey long seq, long formingHigh, long formingLow, int from,
                            @Field(nonNull = true) byte[] nonce, @Field(nonNull = true) byte[] proof) {

    public static final Topic<PeerChallenge> TOPIC = Topic.edge(PeerChallenge.class);
}
