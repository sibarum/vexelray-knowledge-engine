package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A leader that hands over tells a follower to ask for votes at once.
 */
@IntrabufMessage(name = "knowledge.wire.PeerStandNow", compat = Compat.FULL)
public record PeerStandNow(@IdempotencyKey long seq, int from, int to, long term) {

    public static final Topic<PeerStandNow> TOPIC = Topic.edge(PeerStandNow.class);
}
