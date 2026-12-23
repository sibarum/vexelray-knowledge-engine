package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.log.LogPosition;

/**
 * How much of the log the segments hold, and what the records they stand for would have said had they been kept
 * (slice 7 plan §6.3).
 *
 * @param position where the last record covered starts, in this replica's files
 * @param index    its place in the shard's log; 0 if a manifest of format 1 or 2 did not say
 * @param term     its term
 * @param lease    the highest lease among the records covered; {@link Timestamp#ZERO} if none
 */
record Covered(LogPosition position, long index, long term, Timestamp lease) {

    /**
     * A coverage that came with a copy of another replica's store: no record here is its last, and the log goes on in a
     * new segment. Offset 0 says so, where a segment has its header.
     */
    static Covered anew(long segment, long index, long term, Timestamp lease) {
        return new Covered(new LogPosition(segment, 0), index, term, lease);
    }

    /** Whether the log begins anew after it ({@link #anew}). */
    boolean beginsAnew() {
        return index > 0 && position.offset() == 0;
    }
}
