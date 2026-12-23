package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * Records of the leader's log, after the one at {@code prevIndex}; none in a heartbeat.
 */
@IntrabufMessage(name = "knowledge.wire.PeerAppend", compat = Compat.FULL)
public record PeerAppend(@IdempotencyKey long seq, int from, int to, long term, long prevIndex, long prevTerm,
                         long committed, @Field(nonNull = true) List<PeerEntry> entries) {

    public static final Topic<PeerAppend> TOPIC = Topic.edge(PeerAppend.class);
}
