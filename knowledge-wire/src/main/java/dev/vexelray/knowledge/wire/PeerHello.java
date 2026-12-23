package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The first message on a link between two replicas (slice 7 plan N-14), from the one that opened it: which replica it is,
 * of which forming, and a nonce for the other to prove the key over. Answered with {@link PeerChallenge}.
 */
@IntrabufMessage(name = "knowledge.wire.PeerHello", compat = Compat.FULL)
public record PeerHello(@IdempotencyKey long seq, long formingHigh, long formingLow, int from,
                        @Field(nonNull = true) byte[] nonce) {

    public static final Topic<PeerHello> TOPIC = Topic.edge(PeerHello.class);
}
