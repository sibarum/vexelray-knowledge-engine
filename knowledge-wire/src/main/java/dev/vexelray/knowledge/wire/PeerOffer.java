package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * A leader offers a copy of its segments to a follower that is too far behind for its log.
 */
@IntrabufMessage(name = "knowledge.wire.PeerOffer", compat = Compat.FULL)
public record PeerOffer(@IdempotencyKey long seq, int from, int to, long copy, long index, long term,
                        long leaseWall, int leaseLogical, @Field(nonNull = true) List<Long> sizes) {

    public static final Topic<PeerOffer> TOPIC = Topic.edge(PeerOffer.class);
}
