package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.query.AuditSink;
import dev.vexelray.knowledge.index.IndexPlugin;
import dev.vexelray.knowledge.index.IndexPlugins;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.time.PhysicalClock;
import dev.vexelray.knowledge.vector.VectorIndexPlugin;
import dev.vexelray.knowledge.vector.VectorIndexPlugins;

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
 * @param maxRows         {@code query.maxRows} (slice 2 plan §4): the most rows a query holds in memory at once, in
 *                        a sort, a hash join's build side, a grouping, a distinct or a reach's visited nodes;
 *                        1,000,000
 * @param indexes         the secondary index plugins (slice R plan §6.3): the B-tree, or the list given in code
 * @param vectorIndexes   the vector index plugins (architecture.md §10, §17 Q25): HNSW, and any given in code
 * @param checkpoints     when the vector step checkpoints an index to its file (slice 4 plan §7.6)
 * @param feeds           how changefeeds are kept: the log's window and each feed's buffer (slice 5 plan C-8, C-9)
 * @param securityAudit   how long the security audit keeps its records, and which uses of privileges it records
 *                        (M6 plan A-14)
 * @param priority        the limits on priority transactions (slice 6 plan P-6)
 * @param embed           the limits on filling asynchronous embedding versions (slice 6 plan P-9, P-11, P-15)
 * @param replica         how a replica leads: its lease, and the batches it may have out (slice 7 plan N-4, N-17)
 */
public record ShardSettings(PhysicalClock clock, StoreConfig store, SequencerConfig sequencer, long maxOffsetMicros,
                            long retentionMicros, int generatorId, long waitMillis, AuditSink audit, long maxRows,
                            IndexPlugins indexes, VectorIndexPlugins vectorIndexes, CheckpointPolicy checkpoints,
                            FeedSettings feeds, SecurityAuditSettings securityAudit,
                            PrioritySettings priority, EmbedSettings embed, ReplicaSettings replica) {

    /** The slice 1 defaults on the system clock. */
    public static ShardSettings defaults() {
        return new ShardSettings(PhysicalClock.system(), StoreConfig.DEFAULT, SequencerConfig.DEFAULT, 500_000L,
                300_000_000L, 1, 30_000L, null, 1_000_000L, IndexPlugins.builtIn(), VectorIndexPlugins.builtIn(),
                CheckpointPolicy.DEFAULT, FeedSettings.DEFAULT, SecurityAuditSettings.DEFAULT, PrioritySettings.DEFAULT,
                EmbedSettings.DEFAULT, ReplicaSettings.DEFAULT);
    }

    /** The same, leading as {@code replica} says. */
    public ShardSettings with(ReplicaSettings replica) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    public ShardSettings with(PhysicalClock clock) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    public ShardSettings with(StoreConfig store) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same, waiting at most {@code millis} for what a call waits for. */
    public ShardSettings withWait(long millis) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                millis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with retention R, in microseconds. */
    public ShardSettings withRetention(long retentionMicros) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with an audit sink. */
    public ShardSettings with(AuditSink audit) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with {@code query.maxRows}. */
    public ShardSettings withMaxRows(long maxRows) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    public ShardSettings with(SequencerConfig sequencer) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with exactly {@code plugins} as the secondary index plugins: an {@code All<IndexPlugin>}, say. */
    public ShardSettings withIndexes(java.util.List<? extends IndexPlugin> plugins) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, IndexPlugins.of(plugins), vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with {@code plugins} beside the built-in vector index plugins. */
    public ShardSettings withVectorIndexes(VectorIndexPlugin... plugins) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes.with(plugins), checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with changefeeds kept by {@code feeds}. */
    /** These settings with the security audit's retention and what it records (M6 plan A-14). */
    public ShardSettings with(SecurityAuditSettings securityAudit) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    public ShardSettings with(FeedSettings feeds) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with these limits on priority transactions. */
    public ShardSettings with(PrioritySettings priority) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with these limits on filling asynchronous embedding versions. */
    public ShardSettings with(EmbedSettings embed) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }

    /** The same with the vector step checkpointing by {@code checkpoints}. */
    public ShardSettings with(CheckpointPolicy checkpoints) {
        return new ShardSettings(clock, store, sequencer, maxOffsetMicros, retentionMicros, generatorId,
                waitMillis, audit, maxRows, indexes, vectorIndexes, checkpoints, feeds, securityAudit,
                priority, embed, replica);
    }
}
