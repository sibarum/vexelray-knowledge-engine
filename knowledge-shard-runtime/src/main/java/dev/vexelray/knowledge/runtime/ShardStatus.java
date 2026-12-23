package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.runtime.api.TopicKind;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A shard's status, sent up to whatever spawned it (slice R plan R-9): the first engine message to cross a link. A
 * state keyed by shard name, so a parent holds the latest of each, and a server that counts shards (M9) holds one per
 * instance. {@code FULL} compatibility, as the engine's protocol messages are (architecture.md §13): servers and shards
 * on adjacent builds read each other's.
 *
 * @param shard            the shard's name ({@code knowledge.shard})
 * @param recoveredWall    the physical part of what the opening recovered to ({@code Shard.recoveredTo()})
 * @param recoveredLogical its logical part
 * @param generator        the shard's ID generator id
 * @param state            {@link #OPEN} or {@link #CLOSING}
 * @param replica          which of the shard's replicas it is (slice 7): 1 if there is only one; 0 from an older build
 * @param leads            whether it leads the shard, and serves reads and commits
 * @param term             the term it is in, which rises with each election
 */
@IntrabufMessage(name = "knowledge.ShardStatus", minor = 1, compat = Compat.FULL)
public record ShardStatus(String shard, long recoveredWall, int recoveredLogical, int generator, String state,
                          @Field(since = 1) int replica, @Field(since = 1) boolean leads, @Field(since = 1) long term) {

    @TopicKind(TopicKind.Kind.KEYED_STATE)
    public static final Topic<ShardStatus> TOPIC = Topic.state(ShardStatus.class, ShardStatus::shard);

    /** Recovered, and its steps' daemons running. */
    public static final String OPEN = "OPEN";
    /** Its runtime is stopping: the shard closes once its daemons have stopped. */
    public static final String CLOSING = "CLOSING";

    /** What the opening recovered to. */
    public Timestamp recoveredTo() {
        return new Timestamp(recoveredWall, recoveredLogical);
    }
}
