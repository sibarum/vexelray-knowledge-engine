package dev.vexelray.knowledge.txn;

/**
 * How the shard keeps changefeeds (slice 5 plan C-8, C-9).
 *
 * @param windowMicros {@code knowledge.feed.window}: how long after its last commit a flushed log segment is kept for
 *                     feeds from the past, 5 min (R) by default. 0 keeps only what recovery needs, as before slice 5,
 *                     so a feed can start only as far back as the log not yet flushed
 * @param buffer       {@code knowledge.feed.buffer}: the most changes a feed holds for its consumer, 10,000. A feed that
 *                     would hold more is dropped, and taken up again from the log
 */
public record FeedSettings(long windowMicros, int buffer) {

    /** Five minutes, and 10,000 changes. */
    public static final FeedSettings DEFAULT = new FeedSettings(300_000_000L, 10_000);

    public FeedSettings {
        if (windowMicros < 0 || buffer < 1) {
            throw new IllegalArgumentException("a feed window of " + windowMicros + " µs, a buffer of " + buffer);
        }
    }
}
