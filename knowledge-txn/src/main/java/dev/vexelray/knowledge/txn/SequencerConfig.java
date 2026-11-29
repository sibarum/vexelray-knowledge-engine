package dev.vexelray.knowledge.txn;

/**
 * The sequencer's parameters (slice 1 plan §4), in microseconds.
 *
 * @param deadlineMicros    X: a commit must arrive before its snapshot plus this
 * @param idempotencyMicros how long a decided idempotency key is remembered
 * @param rankClampMicros   δ: for ranking, a trusted stamp counts as {@code max(stamp, now − δ)};
 *                          {@link Long#MAX_VALUE} for no clamp, which is the Lean model's rank
 * @param maxBatch          the most commits decided in one step
 * @param cacheCapacity     the timestamp cache's intervals
 */
public record SequencerConfig(long deadlineMicros, long idempotencyMicros, long rankClampMicros, int maxBatch,
                              int cacheCapacity) {

    /** X = 10 s, a 10 min idempotency window, δ = max_offset = 500 ms, batches of up to 1,000, 100,000 intervals. */
    public static final SequencerConfig DEFAULT =
            new SequencerConfig(10_000_000L, 600_000_000L, 500_000L, 1_000, 100_000);

    public SequencerConfig {
        if (deadlineMicros < 1 || idempotencyMicros < 0 || rankClampMicros < 0 || maxBatch < 1 || cacheCapacity < 1) {
            throw new IllegalArgumentException("bad sequencer config");
        }
    }
}
