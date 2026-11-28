package dev.vexelray.knowledge.storage.log;

import java.util.Arrays;

/**
 * A record read back from the log.
 *
 * @param position where it starts
 * @param type     its type, one of {@link LogFormat}'s record types
 * @param payload  its bytes
 */
public record LogRecord(LogPosition position, int type, byte[] payload) {

    /** The payload as a commit; only for {@link LogFormat#COMMIT} records. */
    public CommitRecord commit() {
        if (type != LogFormat.COMMIT) {
            throw new IllegalStateException("record type " + type + " is not a commit");
        }
        return CommitRecord.decode(payload);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof LogRecord r && position.equals(r.position) && type == r.type
                && Arrays.equals(payload, r.payload);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * position.hashCode() + type) + Arrays.hashCode(payload);
    }
}
