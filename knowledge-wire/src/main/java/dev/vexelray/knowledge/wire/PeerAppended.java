package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The answer to {@link PeerAppend}, once what it brought is on disk.
 */
@IntrabufMessage(name = "knowledge.wire.PeerAppended", compat = Compat.FULL)
public record PeerAppended(@IdempotencyKey long seq, int from, int to, long term, boolean matches, long prev,
                           long index) {

    public static final Topic<PeerAppended> TOPIC = Topic.edge(PeerAppended.class);
}
