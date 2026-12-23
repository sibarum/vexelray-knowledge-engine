package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Asks how the other replica is, about once a second: {@code sent} is the asker's own, and comes back.
 */
@IntrabufMessage(name = "knowledge.wire.PeerPing", compat = Compat.FULL)
public record PeerPing(@IdempotencyKey long seq, long sent) {

    public static final Topic<PeerPing> TOPIC = Topic.edge(PeerPing.class);
}
