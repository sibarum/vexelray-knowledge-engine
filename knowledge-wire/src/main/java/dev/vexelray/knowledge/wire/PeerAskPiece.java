package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The follower asks for the next piece of the copy it was offered.
 */
@IntrabufMessage(name = "knowledge.wire.PeerAskPiece", compat = Compat.FULL)
public record PeerAskPiece(@IdempotencyKey long seq, int from, int to, long copy, int file, long offset) {

    public static final Topic<PeerAskPiece> TOPIC = Topic.edge(PeerAskPiece.class);
}
