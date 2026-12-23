package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The proof, by the replica that opened the link, that it has the key too. Nothing else a replica sends is heard before.
 */
@IntrabufMessage(name = "knowledge.wire.PeerProof", compat = Compat.FULL)
public record PeerProof(@IdempotencyKey long seq, @Field(nonNull = true) byte[] proof) {

    public static final Topic<PeerProof> TOPIC = Topic.edge(PeerProof.class);
}
