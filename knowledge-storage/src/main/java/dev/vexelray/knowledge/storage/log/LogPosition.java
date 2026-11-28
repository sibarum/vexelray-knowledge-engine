package dev.vexelray.knowledge.storage.log;

/**
 * Where a record starts in the log: its segment's number and its byte offset there. Ordered as the log is.
 *
 * @param segment the segment's number, from 1
 * @param offset  the record's first byte in the segment
 */
public record LogPosition(long segment, long offset) implements Comparable<LogPosition> {

    @Override
    public int compareTo(LogPosition o) {
        int c = Long.compare(segment, o.segment);
        return c != 0 ? c : Long.compare(offset, o.offset);
    }

    @Override
    public String toString() {
        return segment + ":" + offset;
    }
}
