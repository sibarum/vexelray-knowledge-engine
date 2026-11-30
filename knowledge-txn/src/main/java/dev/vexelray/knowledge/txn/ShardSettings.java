package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.query.AuditSink;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.time.PhysicalClock;

/**
 * One shard's settings (slice 1 plan §4).
 *
 * @param clock           physical time
 * @param store           the version store's sizes
 * @param sequencer       X, the idempotency window, δ and batch sizes
 * @param maxOffsetMicros {@code max_offset}: 500 ms
 * @param retentionMicros R: how long old versions are kept for read-only snapshots, 5 min
 * @param generatorId     the ID generator's id, used when the shard is created; fixed thereafter
 * @param waitMillis      how long a read waits for the applied watermark, a commit for its outcome, an allocation
 *                        for the ID generator's reservation
 * @param audit           where each query's audit record goes (slice 2 plan §4), or {@code null}
 */
public record ShardSettings(PhysicalClock clock, StoreConfig store, SequencerConfig sequencer, long maxOffsetMicros,
                            long retentionMicros, int generatorId, long waitMillis, AuditSink audit) {

    /** The slice 1 defaults on the system clock. */
    public static ShardSettings defaults() {
        return new ShardSettings(PhysicalClock.system(), StoreConfig.DEFAULT, SequencerConfig.DEFAULT, 500_000L,
                300_000_000L, 1, 30_000L, null);
    }

    public ShardSettings with(PhysicalClock clock) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit);
    }

    public ShardSettings with(StoreConfig store) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit);
    }

    /** The same with retention R, in microseconds. */
    public ShardSettings withRetention(long retentionMicros) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit);
    }

    /** The same with an audit sink. */
    public ShardSettings with(AuditSink audit) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit);
    }

    public ShardSettings with(SequencerConfig sequencer) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit);
    }
}
