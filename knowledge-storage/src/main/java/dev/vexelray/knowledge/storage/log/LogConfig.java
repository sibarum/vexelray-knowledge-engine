package dev.vexelray.knowledge.storage.log;

/**
 * The log's sizes.
 *
 * @param segmentBytes   a segment is sealed and the next begun once a record would take it past this; a single
 *                       record larger than this still gets a segment of its own
 * @param maxRecordBytes the largest record payload written or accepted on recovery
 */
public record LogConfig(int segmentBytes, int maxRecordBytes) {

    /** 64 MiB segments, 16 MiB records. */
    public static final LogConfig DEFAULT = new LogConfig(64 << 20, 16 << 20);

    public LogConfig {
        if (segmentBytes < LogFormat.HEADER_FRAME_BYTES + 64 || maxRecordBytes < 1) {
            throw new IllegalArgumentException("segment " + segmentBytes + ", record " + maxRecordBytes);
        }
    }
}
