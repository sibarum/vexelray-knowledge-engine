package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The answer to {@link PeerAskVote}.
 */
@IntrabufMessage(name = "knowledge.wire.PeerVoted", compat = Compat.FULL)
public record PeerVoted(@IdempotencyKey long seq, int from, int to, long term, boolean trial, boolean granted) {

    public static final Topic<PeerVoted> TOPIC = Topic.edge(PeerVoted.class);
}
