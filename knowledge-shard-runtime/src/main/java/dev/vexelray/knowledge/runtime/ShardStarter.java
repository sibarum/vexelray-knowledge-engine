package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.index.BTreeIndex;
import dev.vexelray.knowledge.index.IndexPlugin;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.txn.SequencerConfig;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.EmbedSettings;
import dev.vexelray.knowledge.txn.FeedSettings;
import dev.vexelray.knowledge.txn.PrioritySettings;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.SecurityAuditSettings;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.txn.Wakeup;
import dev.vexelray.runtime.api.All;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Default;
import dev.vexelray.runtime.api.Provides;
import dev.vexelray.runtime.api.Setting;
import sibarum.atchung.Sender;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * The shard's parts, for a runtime to list as a starter (slice R plan §6.3): the {@code Shard}, opened and recovered
 * before any daemon is built (R-8); the {@code Engine} over it (R-2); the {@code Wakeup} that turns the shard's wakes
 * into {@link Wake} messages (R-5); the settings (R-10); the index plugins, as {@code All<IndexPlugin>}; and the six
 * daemons that host the shard's steps (R-4, §6.2), with the one that sends its {@link ShardStatus} (R-9).
 *
 * <p>The runtime closes the shard after every daemon has stopped, since it is a provided {@code AutoCloseable}; a
 * recovery that fails throws out of its recipe, which fails the start.
 */
@Configuration(daemons = {SequencerDaemon.class, FlusherDaemon.class, CompactorDaemon.class, BuilderDaemon.class,
        VectorsDaemon.class, CoverageDaemon.class, StatusDaemon.class})
public final class ShardStarter {

    public ShardStarter() {
    }

    /** The B-tree, the index kind every index is until an index definition names one (slice R, W1). */
    @Provides
    public IndexPlugin btree() {
        return BTreeIndex.PLUGIN;
    }

    /**
     * The shard's wakes as {@link Wake} messages, from whatever thread queued the work: a commit arrives from the thread
     * that calls it. A state keyed by step, so a burst collapses and nothing blocks.
     */
    @Provides
    public Wakeup wakeup(Sender<Wake> wakes) {
        return step -> wakes.send(new Wake(step));
    }

    /**
     * The shard's settings (R-10), each with the engine's default. Durations are spelled as the runtime's are
     * ({@code 500ms}, {@code 5m}); sizes are bytes. A default: a runtime that provides its own settings replaces it,
     * as the suites' runtime does (slice R plan W3).
     */
    @Provides
    @Default
    public ShardSettings settings(@Setting(value = "knowledge.maxOffset", def = "500ms") String maxOffset,
                                  @Setting(value = "knowledge.retention", def = "5m") String retention,
                                  @Setting(value = "knowledge.generator", def = "1") int generator,
                                  @Setting(value = "knowledge.store.memtableBytes", def = "67108864") long memtableBytes,
                                  @Setting(value = "knowledge.store.blockBytes", def = "16384") int blockBytes,
                                  @Setting(value = "knowledge.store.compactionWidth", def = "4") int compactionWidth,
                                  @Setting(value = "knowledge.store.sizeRatio", def = "4") float sizeRatio,
                                  @Setting(value = "knowledge.store.maxSegments", def = "16") int maxSegments,
                                  @Setting(value = "knowledge.store.logSegmentBytes", def = "67108864") int logBytes,
                                  @Setting(value = "knowledge.sequencer.deadline", def = "10s") String deadline,
                                  @Setting(value = "knowledge.sequencer.maxBatch", def = "1000") int maxBatch,
                                  @Setting(value = "knowledge.feed.window", def = "5m") String feedWindow,
                                  @Setting(value = "knowledge.feed.buffer", def = "10000") int feedBuffer,
                                  @Setting(value = "knowledge.audit.retention", def = "30d") String auditRetention,
                                  @Setting(value = "knowledge.audit.privileges", def = "first") String auditPrivileges,
                                  @Setting(value = "knowledge.priority.rows", def = "100000") long priorityRows,
                                  @Setting(value = "knowledge.priority.max", def = "4") int priorityMax,
                                  @Setting(value = "knowledge.priority.age", def = "1h") String priorityAge,
                                  @Setting(value = "knowledge.embed.pending", def = "100000") int embedPending,
                                  @Setting(value = "knowledge.embed.lease", def = "60s") String embedLease,
                                  @Setting(value = "knowledge.embed.inflight", def = "256") int embedInflight,
                                  @Setting(value = "knowledge.replica.lease", def = "3s") String replicaLease,
                                  @Setting(value = "knowledge.replica.batches", def = "8") int replicaBatches,
                                  @Setting(value = "knowledge.replica.keep", def = "1073741824") long replicaKeep,
                                  @Setting(value = "knowledge.replica.heartbeat", def = "100ms") String replicaHeartbeat,
                                  @Setting(value = "knowledge.replica.election", def = "1s") String replicaElection,
                                  @Setting(value = "knowledge.replica.slow", def = "100ms") String replicaSlow,
                                  All<IndexPlugin> indexes) {
        ShardSettings d = ShardSettings.defaults();
        LogConfig log = new LogConfig(logBytes, StoreConfig.DEFAULT.log().maxRecordBytes());
        StoreConfig store = new StoreConfig(log, memtableBytes, blockBytes, compactionWidth, sizeRatio, maxSegments);
        SequencerConfig s = SequencerConfig.DEFAULT;
        SequencerConfig sequencer = new SequencerConfig(Durations.micros(deadline), s.idempotencyMicros(),
                s.rankClampMicros(), maxBatch, s.cacheCapacity());
        return new ShardSettings(d.clock(), store, sequencer, Durations.micros(maxOffset), Durations.micros(retention),
                generator, d.waitMillis(), d.audit(), d.maxRows(), d.indexes(), d.vectorIndexes(), d.checkpoints(),
                new FeedSettings(Durations.micros(feedWindow), feedBuffer), auditSettings(auditRetention, auditPrivileges),
                new PrioritySettings(priorityRows, priorityMax, Durations.micros(priorityAge)),
                new EmbedSettings(embedPending, Durations.micros(embedLease), embedInflight),
                new ReplicaSettings(Durations.micros(replicaLease), replicaBatches, replicaKeep,
                        Durations.parse(replicaHeartbeat).toMillis(), Durations.parse(replicaElection).toMillis(),
                        2 * Durations.parse(replicaElection).toMillis(), Durations.parse(replicaSlow).toMillis()))
                .withIndexes(indexes.list());
    }

    /** The security audit's settings (M6 plan A-14): {@code knowledge.audit.privileges} is {@code first} or {@code all}. */
    static SecurityAuditSettings auditSettings(String retention, String privileges) {
        boolean all = switch (privileges.strip()) {
            case "first" -> false;
            case "all" -> true;
            default -> throw new IllegalArgumentException("knowledge.audit.privileges is first or all, not '"
                    + privileges + "'");
        };
        return new SecurityAuditSettings(Durations.micros(retention), all);
    }

    /**
     * The shard's files: the directory {@code knowledge.dir}. A default: a runtime that provides its own {@code FileIO}
     * replaces it, as the suites' runtime does with their in-memory files (slice R plan W3).
     */
    @Provides
    @Default
    public FileIO files(@Setting(value = "knowledge.dir", def = "data") String dir) {
        try {
            return new DirectoryFileIO(Path.of(dir));
        } catch (IOException e) {
            throw new UncheckedIOException("could not open the shard's directory " + dir, e);
        }
    }

    /**
     * Holds the shard's directory while this runtime runs, against a second server and the tool that forms replicas
     * (slice 7 plan §6.5). Files that are not in a directory of their own have nothing to hold.
     */
    @Provides
    public StoreLock lock(FileIO files) {
        try {
            return new StoreLock(files instanceof DirectoryFileIO d ? d.lock() : () -> { });
        } catch (IOException e) {
            throw new UncheckedIOException("could not take the shard's directory", e);
        }
    }

    /**
     * The shard in its files, opened and recovered here, before any daemon is built (R-8). Its opening wakes every
     * step, before any daemon hears, so each daemon calls its step once as it starts. A default: a runtime whose shard
     * may be one of several replicas lists {@link ReplicaStarter}, which opens it as that.
     */
    @Provides
    @Default
    public Shard shard(FileIO files, ShardSettings settings, Wakeup wakeup, StoreLock lock) {
        try {
            return Shard.open(files, settings, wakeup);
        } catch (IOException e) {
            throw new UncheckedIOException("could not open the shard", e);
        }
    }

    /** The engine over the shard (R-2): a value of this runtime only, for a daemon of it to take. */
    @Provides
    public Engine engine(Shard shard) {
        return new ShardEngine(shard);
    }
}
