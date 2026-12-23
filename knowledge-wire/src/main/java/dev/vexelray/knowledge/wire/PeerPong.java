package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The answer to {@link PeerPing}: what the log lines need to tell a slow disk, a slow link, a clock that is off and a
 * replica that stood still from each other (slice 7 plan §6.8).
 *
 * @param sent   as asked
 * @param clock  the answerer's physical clock, in microseconds
 * @param forced the longest its disk took to keep a write to the log since it last answered, in microseconds
 * @param paused the longest it stood still in the last minute, in milliseconds
 */
@IntrabufMessage(name = "knowledge.wire.PeerPong", compat = Compat.FULL)
public record PeerPong(@IdempotencyKey long seq, long sent, long clock, long forced, long paused) {

    public static final Topic<PeerPong> TOPIC = Topic.edge(PeerPong.class);
}
