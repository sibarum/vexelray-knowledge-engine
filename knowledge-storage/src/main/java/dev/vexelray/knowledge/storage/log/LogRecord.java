package dev.vexelray.knowledge.storage.log;

import java.util.Arrays;

/**
 * A record read back from the log.
 *
 * @param position where it starts, in this replica's files
 * @param index    its place in the shard's log, the same on every replica; 0 for one of a format 1 segment read by
 *                 itself, whose place that segment does not say
 * @param term     the term of the leader that wrote it; 0 before there were leaders
 * @param type     its type, one of {@link LogFormat}'s record types
 * @param payload  its bytes
 */
public record LogRecord(LogPosition position, long index, long term, int type, byte[] payload) {

    /** The payload as a commit; only for {@link LogFormat#COMMIT} records. */
    public CommitRecord commit() {
        if (type != LogFormat.COMMIT) {
            throw new IllegalStateException("record type " + type + " is not a commit");
        }
        return CommitRecord.decode(payload);
    }

    /** The payload as a lease; only for {@link LogFormat#LEASE} records. */
    public LeaseRecord lease() {
        if (type != LogFormat.LEASE) {
            throw new IllegalStateException("record type " + type + " is not a lease");
        }
        return LeaseRecord.decode(payload);
    }

    LogRecord at(long index) {
        return new LogRecord(position, index, term, type, payload);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof LogRecord r && position.equals(r.position) && index == r.index && term == r.term
                && type == r.type && Arrays.equals(payload, r.payload);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * position.hashCode() + Long.hashCode(index)) + type) + Arrays.hashCode(payload);
    }
}
