package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * That piece.
 */
@IntrabufMessage(name = "knowledge.wire.PeerPiece", compat = Compat.FULL)
public record PeerPiece(@IdempotencyKey long seq, int from, int to, long copy, int file, long offset,
                        @Field(nonNull = true) byte[] bytes) {

    public static final Topic<PeerPiece> TOPIC = Topic.edge(PeerPiece.class);
}
