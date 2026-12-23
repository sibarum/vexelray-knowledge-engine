package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A replica asks another for its vote, or with {@code trial} whether it would have it.
 */
@IntrabufMessage(name = "knowledge.wire.PeerAskVote", compat = Compat.FULL)
public record PeerAskVote(@IdempotencyKey long seq, int from, int to, long term, boolean trial, long lastIndex,
                          long lastTerm) {

    public static final Topic<PeerAskVote> TOPIC = Topic.edge(PeerAskVote.class);
}
