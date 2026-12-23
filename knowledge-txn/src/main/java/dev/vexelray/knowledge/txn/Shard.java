package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.index.IndexPlugin;
import dev.vexelray.knowledge.index.IndexPlugins;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.ClockOffsetException;
import dev.vexelray.knowledge.time.Hlc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * One shard's transactional core (slice 1 plan §7.4, §7.5): the version store, the sequencer, the catalog and the ID
 * generator, and the transactions over them. It owns no threads: {@link #steps()} are for a driver to call.
 * {@code ShardEngine} wraps it as an {@code Engine}.
 *
 * <p>It is in two parts (slice 7 plan §6.4). What is here every replica has: the store, the catalog, and what is kept
 * from the commits applied. What decides and writes only the {@link Leader} has, which comes with {@link #lead} and
 * goes with {@link #follow}. Without one, whatever needs it is refused as {@link NotLeader}. The {@link Replica} says
 * when: a shard with one leads from when it opens, one of several ({@link #openReplica}) when it is elected.
 */
public final class Shard implements AutoCloseable {

    final VersionStore store;
    final Replica replica;
    /** What only a leader has; {@code null} while this replica does not lead. */
    private volatile Leader leader;
    /**
     * The newest commit applied, or what the shard recovered to: the log's later commits, by this leader or another, are
     * all above it. The engine's own rows do not count.
     */
    private volatile Timestamp newest;
    /** The highest stamp of any row applied, the engine's own among them: a leader's clock must be past it. */
    private volatile Timestamp highest;
    final Catalog catalog;
    final SecurityCatalog security;
    /** {@link Access} by role, schema and security state: both are cached by version, so identity is enough. */
    private final Map<Object, Access> accesses = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Object, Access> e) {
            return size() > 256;
        }
    };
    final Hlc hlc;
    final ShardSettings settings;
    final Registry registry = new Registry();
    final VectorIndexes vectors;
    /** What the asynchronous embedding versions still lack (slice 6 plan §6.4). */
    final Coverages coverages;
    /** Where changefeeds come from: the log kept for the feed window, and each published batch (slice 5 plan C-8). */
    final FeedLog feeds;
    final Wakeup wakeup;
    /** The security audit (M6 plan A-14). */
    final SecurityAudit audit;
    private final Map<TableDef, List<NamedCheck>> compiledChecks = new ConcurrentHashMap<>();
    private final AtomicLong txnIds;
    /** The applied watermark as the shard opened: what its recovery reached. */
    private final Timestamp recoveredTo;
    /** Open snapshots and how many transactions hold each: what holds back the GC horizon. */
    private final ConcurrentSkipListMap<Timestamp, Integer> snapshots = new ConcurrentSkipListMap<>();

    private Shard(VersionStore store, Hlc hlc, ShardSettings settings, Wakeup wakeup, Maker maker)
            throws IOException {
        this.store = store;
        this.catalog = new Catalog(store);
        this.security = new SecurityCatalog(store);
        this.hlc = hlc;
        this.settings = settings;
        this.wakeup = wakeup;
        this.txnIds = new AtomicLong(hlc.current().wallMicros() << 4);
        this.recoveredTo = hlc.current();
        this.newest = recoveredTo;
        this.highest = recoveredTo;
        this.vectors = new VectorIndexes(this, catalog.at(Timestamp.MAX));
        this.coverages = new Coverages(this, settings.embed());
        this.feeds = new FeedLog(store, this::closed, settings.clock()::nowMicros, settings.feeds(), recoveredTo);
        store.wakeups(() -> wakeup.wake(Step.FLUSHER), () -> wakeup.wake(Step.COMPACTOR));
        this.audit = new SecurityAudit(store, hlc, settings.securityAudit());
        audit.wake(() -> wakeup.wake(Step.SEQUENCER));
        this.replica = maker.make(store, new ReplicaHost());
    }

    /** Makes the replica of a shard. */
    interface Maker {
        Replica make(VersionStore store, Replica.Host host) throws IOException;
    }

    /** What the replica tells this shard. */
    private final class ReplicaHost implements Replica.Host {

        @Override
        public void lead(Lead lead, Timestamp served) throws IOException {
            Shard.this.lead(lead, served);
            for (String step : Step.NAMES) {
                wakeup.wake(step);
            }
        }

        @Override
        public void follow(String why) {
            Shard.this.follow(why);
        }

        @Override
        public void applied(List<LogRecord> records) {
            List<CommitRecord> commits = new ArrayList<>(records.size());
            List<LogPosition> positions = new ArrayList<>(records.size());
            for (LogRecord r : records) {
                if (r.type() == LogFormat.COMMIT) {
                    commits.add(r.commit());
                    positions.add(r.position());
                }
            }
            Shard.this.applied(commits, positions);
            published();
        }

        @Override
        public void committed() {
            wakeup.wake(Step.SEQUENCER);
        }

        @Override
        public Timestamp newest() {
            return highest;
        }
    }

    /** The lead of a store's only replica, for a sequencer without a shard. */
    static Lead alone(VersionStore store) throws IOException {
        Lead[] got = {null};
        Replica r = new Replica(store, ShardSettings.defaults(), Peers.NONE, new Replica.Host() {
            @Override
            public void lead(Lead lead, Timestamp served) {
                got[0] = lead;
            }

            @Override
            public void follow(String why) {
                throw new IllegalStateException("the only replica stopped leading: " + why);
            }

            @Override
            public void applied(List<LogRecord> records) {
            }

            @Override
            public void committed() {
            }

            @Override
            public Timestamp newest() {
                return Timestamp.ZERO;
            }
        }, Timestamp.ZERO, () -> 0, 0);
        r.step(List.of());
        return got[0];
    }

    // ---- leading and following (slice 7 plan §6.4) ----

    /**
     * Takes the lead: makes what only a leader has, and opens it. Its first batch grants its lease and reserves IDs,
     * and until that is committed and applied nothing is read or decided. The caller has seen to it that the clock is
     * past every read that may have been served before, and past every commit; and that no step of the last leader is
     * running.
     *
     * @param served at or above every read served before
     */
    void lead(Lead lead, Timestamp served) throws IOException {
        if (leader != null) {
            throw new IllegalStateException("it leads already");
        }
        Sequencer sequencer = Sequencer.open(store, lead, settings.replica(), SequencerClock.of(hlc),
                settings.sequencer(), served, this::describe);
        IdGenerator generator = IdGenerator.open(store, settings.clock(), settings.generatorId(),
                settings.waitMillis());
        generator.renewal(() -> wakeup.wake(Step.SEQUENCER));
        sequencer.systemWriter(Sequencer.both(generator, audit));
        sequencer.applied(this::applied);
        sequencer.wakeups(() -> wakeup.wake(Step.SEQUENCER), this::published);
        sequencer.leaseWaits(waited -> {
            if (waited >= settings.replica().slowMillis()) {
                replica.event(new ReplicaEvent.LeaseWait(waited));
            }
        });
        Leader l = new Leader(this, sequencer, generator);
        l.builder.recover();
        leader = l;
        sequencer.publish();
    }

    /**
     * Leads no more: everything queued is refused as {@link NotLeader}, everything open ends, and what was on its way
     * to be committed is in doubt. What every replica has stays.
     */
    void follow(String why) {
        Leader l = leader;
        if (l != null) {
            l.stop(why);
            newest = Timestamp.max(newest, l.sequencer.settledTo());
            leader = null;
            audit.again();
        }
    }

    /**
     * One step of its replica (slice 7 plan §6.5): takes what the others sent, and what the time asks for. For a shard
     * opened by {@link #openReplica}, by one thread, whenever something is heard and at {@link #replicateAt}.
     *
     * @return whether the shard goes on. If not, a copy of the leader's store has taken this one's place: close it and
     *         open it again
     */
    public boolean replicate(List<PeerMessage> heard) throws IOException {
        replica.step(heard);
        return !replica.copied();
    }

    /** When {@link #replicate} is due though nothing is heard, by the clock given to {@link #openReplica}. */
    public long replicateAt() {
        return replica.wakeAt();
    }

    /** The replicas its store was formed as one of; {@code null} if it never was. */
    public Replicas replicas() {
        return store.replicas();
    }

    /** Where its replica stands: who leads, and what a leader knows of the others. */
    public Replication replication() {
        return replica.replication();
    }

    /**
     * What happened to its replica since this was last asked: for whoever calls {@link #replicate}, who logs it. None
     * for a shard with one replica.
     */
    public List<ReplicaEvent> replicaEvents() {
        return replica.events();
    }

    /**
     * Hands the lead over (slice 7, W7), for a planned restart of this replica: to {@code to}, or with 0 to the one
     * furthest along. Recorded in the audit first, and committed. From then on this replica decides nothing; the new
     * leader serves once this one's lease is over.
     *
     * @param by the role that asked
     * @return the replica that is to lead
     * @throws EngineException if none can take the lead; this one leads on
     */
    public int handOver(int to, String by) {
        leader();
        int next = replica.mayTake(to);
        Replication r = replica.replication();
        if (!audit.keep(by, dev.vexelray.knowledge.api.security.SecurityEvent.LEAD_HANDED_OVER, "from replica "
                + r.self() + ", in term " + r.term() + ", to replica " + next, HAND_OVER_MILLIS)) {
            leader();
            throw new EngineException("the lead was not handed over: its record in the audit was not committed within "
                    + HAND_OVER_MILLIS + " ms");
        }
        try {
            replica.handOver(next, by);
        } catch (IOException e) {
            throw new EngineException("the lead was not handed over: " + e.getMessage(), e);
        }
        return next;
    }

    /** How long a handing over waits for its record in the audit to be committed. */
    private static final long HAND_OVER_MILLIS = 5_000;

    /** How many bytes of log there are from record {@code index} on: what a replica that far has still to be sent. */
    public long logBytesFrom(long index) throws IOException {
        return store.logBytesFrom(index);
    }

    /** The longest the disk took to keep a write to the log since this was last asked, in microseconds. */
    public long slowestForce() {
        return replica.slowestForce();
    }

    /** Whether this replica leads the shard, and takes reads and commits. */
    public boolean leads() {
        return leader != null;
    }

    /** What this replica has as the leader. */
    Leader leader() {
        Leader l = leader;
        if (l == null) {
            throw new NotLeader("this replica does not lead the shard", false);
        }
        return l;
    }

    /**
     * The applied watermark, for what is kept from the commits applied: all at or below it are, and none is still to
     * come, from this leader or a later one. Without anybody reading, it stops at the lease, or at the newest commit
     * if that is later. On the leader it is never above what may be read: a batch being applied counts once it all is.
     */
    Timestamp watermark() {
        Leader l = leader;
        if (l == null) {
            return newest;
        }
        Timestamp mayBeRead = l.sequencer.appliedWatermark();
        return Timestamp.min(mayBeRead, Timestamp.max(newest, l.sequencer.settledTo()));
    }

    /** Where nothing at or below is still to be committed: what may be promised to a client. */
    private Timestamp closed() {
        Leader l = leader;
        return l == null ? newest : l.sequencer.closed();
    }

    /**
     * Opens the shard in {@code io}, recovering it.
     *
     * <p>Every read served before the restart was at or below the last lease in the log, and at most {@code max_offset}
     * ahead of physical time then (the HLC's bound). So a shard that existed before waits until physical time is past
     * the lower of the lease and {@code open time + max_offset}, before it serves anything: not at all if it was down
     * for as long as a lease. Every timestamp it issues afterwards is above every read served before, and its timestamp
     * cache starts from there, without its clock running ahead of physical time. A new shard has served nothing and
     * does not wait. The clock also restarts above every commit timestamp in the store.
     */
    public static Shard open(FileIO io, ShardSettings settings) throws IOException {
        return open(io, settings, Wakeup.NONE);
    }

    /**
     * Opens the shard in {@code io}, recovering it, telling {@code wakeup} whenever work is queued for one of its
     * {@link #steps()} (slice R plan §6.1), and once for each step as it opens. Otherwise as {@link #open(FileIO,
     * ShardSettings)}.
     */
    public static Shard open(FileIO io, ShardSettings settings, Wakeup wakeup) throws IOException {
        VersionStore store = VersionStore.open(io, settings.store());
        try {
            Replicas of = store.replicas();
            if (of != null && of.members().size() > 1) {
                throw new StoreCorruptedException("this store is replica " + of.self() + " of " + of.members()
                        + ": it is not to be opened as the only one");
            }
            Timestamp served = served(store, settings);
            try {
                settings.clock().waitUntil(served.wallMicros() + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted waiting out the last lease on restart", e);
            }
            Shard shard = open(store, settings, wakeup, served, (s, host) ->
                    new Replica(s, settings, Peers.NONE, host, served, () -> 0, 0));
            shard.replica.step(List.of());      // leads, and wakes each step for what recovery left
            return shard;
        } catch (IOException | RuntimeException e) {
            store.close();
            throw e;
        }
    }

    /**
     * Opens one of a shard's several replicas (slice 7 plan §6.5), whose store was formed as one. It follows until it is
     * elected: {@link #replicate} is what makes anything happen. Its {@link #steps()} are called as any shard's.
     *
     * @param peers  the way to the others
     * @param millis time for elections, in milliseconds of a clock that does not go back
     * @param seed   for the random part of election times: another for each replica
     */
    public static Shard openReplica(FileIO io, ShardSettings settings, Wakeup wakeup, Peers peers, LongSupplier millis,
                                    long seed) throws IOException {
        return openReplica(io, settings, wakeup, (store, host) ->
                new Replica(store, settings, peers, host, Timestamp.ZERO, millis, seed));
    }

    static Shard openReplica(FileIO io, ShardSettings settings, Wakeup wakeup, Maker maker) throws IOException {
        VersionStore store = VersionStore.open(io, settings.store());
        try {
            if (store.replicas() == null || store.replicas().members().size() == 1) {
                throw new StoreCorruptedException("this store is not one of several replicas");
            }
            if (store.replicas().self() == 0) {
                throw new StoreCorruptedException("this store was formed as one of replicas "
                        + store.replicas().members() + " and not told which");
            }
            Shard shard = open(store, settings, wakeup, Timestamp.ZERO, maker);
            for (String step : Step.NAMES) {
                wakeup.wake(step);
            }
            return shard;
        } catch (IOException | RuntimeException e) {
            store.close();
            throw e;
        }
    }

    /** The shard over {@code store}, whose clock starts above {@code served} and every commit applied. */
    private static Shard open(VersionStore store, ShardSettings settings, Wakeup wakeup, Timestamp served, Maker maker)
            throws IOException {
        Timestamp floor = served;
        for (LogRecord r : store.replayed()) {
            if (r.type() == LogFormat.COMMIT) {
                floor = Timestamp.max(floor, r.commit().commitTs());
            }
        }
        Timestamp flushed = store.newestInSegments();
        if (flushed.equals(Timestamp.MAX)) {            // not known; the row that must never be written beneath is
            flushed = store.newestTimestampIn(SystemObjects.GENERATOR, new byte[0], null);
        }
        floor = flushed == null ? floor : Timestamp.max(floor, flushed);
        return new Shard(store, new Hlc(settings.clock(), settings.maxOffsetMicros(), floor), settings, wakeup, maker);
    }

    /**
     * At or above every read served from {@code store} before this opening. All of them were this replica's own, whose
     * clock this is, so what bounds a read by the clock holds as well as the lease.
     */
    private static Timestamp served(VersionStore store, ShardSettings settings) {
        if (store.recovered().records().isEmpty() && store.segmentCount() == 0) {
            return Timestamp.ZERO;
        }
        Timestamp ahead = Timestamp.ofMicros(settings.clock().nowMicros() + settings.maxOffsetMicros());
        // A store from before there were leases has none, and one whose segments do not say how new they are may hold a
        // commit ahead of the clock.
        return store.lease().equals(Timestamp.ZERO) || store.newestInSegments().equals(Timestamp.MAX) ? ahead
                : Timestamp.min(ahead, store.lease());
    }

    /** The sequencer, the flusher, the compactor, the index builder, the vector indexes' step and coverage's, for a driver. */
    public List<Step> steps() {
        return List.of(
                new Step(Step.SEQUENCER, () -> {
                    Leader l = leader;
                    return l != null && l.sequencer.step();
                }),
                new Step(Step.FLUSHER, store::flushStep),
                new Step(Step.COMPACTOR, () -> {
                    Leader l = leader;
                    boolean ended = l != null && l.priorities.step();
                    boolean merged = store.compactStep(horizon());
                    return ended | merged | (l != null && audit.prune());
                }),
                new Step(Step.BUILDER, () -> {
                    Leader l = leader;
                    return l != null && l.builder.step();
                }),
                new Step(Step.VECTORS, vectors::step),
                new Step(Step.COVERAGE, coverages::step));
    }

    /** A published batch, applied: onto the vector and coverage steps' lists; a catalog write may register a build. */
    void applied(List<CommitRecord> records, List<LogPosition> positions) {
        vectors.applied(records, positions);
        coverages.applied(records);
        feeds.applied(records, positions);
        Timestamp to = newest;
        Timestamp all = highest;
        for (CommitRecord r : records) {
            all = Timestamp.max(all, r.commitTs());
            // The engine's own rows are stamped for themselves, and say nothing of the transactions' commits.
            if (r.txnId() != FeedLog.OWN) {
                to = Timestamp.max(to, r.commitTs());
            }
        }
        highest = all;
        newest = to;                            // once the trackers have the records: they read this as "nothing more"
        Leader l = leader;
        if (l == null) {
            return;
        }
        for (CommitRecord r : records) {
            for (CommitRecord.Write w : r.writes()) {
                if (w.objectId() == SystemObjects.TABLE) {
                    l.builder.awaitingRead = true;
                    return;
                }
            }
        }
    }

    /** After a publish, once reads at it are let through: wakes the steps that wait for that. */
    private void published() {
        feeds.published();
        Leader l = leader;
        if (l != null && (l.builder.awaitingRead || l.builder.awaitingClaims)) {
            wakeup.wake(Step.BUILDER);
        }
        if (vectors.published()) {
            wakeup.wake(Step.VECTORS);
        }
        if (coverages.published()) {
            wakeup.wake(Step.COVERAGE);
        }
    }

    /**
     * What this opening recovered to: the applied watermark as the shard opened, at or above every commit it
     * recovered; {@link Timestamp#ZERO} for a new shard. Reported upward in a shard's status (slice R plan R-9).
     */
    public Timestamp recoveredTo() {
        return recoveredTo;
    }

    /** This shard's settings. */
    public ShardSettings settings() {
        return settings;
    }

    /** The HNSW indexes (slice 4 plan §7.5). */
    public VectorIndexes vectors() {
        return vectors;
    }

    /** Where changefeeds come from (slice 5 plan C-8): the log kept for the feed window, and each published batch. */
    public FeedLog feeds() {
        return feeds;
    }

    /**
     * A changefeed of the changes committed after {@code options}' start to its tables (slice 5 plan C-8, C-9). The
     * caller's thread reads it; a consumer that waits on nothing else is told by {@link FeedLog#onReady} when it may
     * have more.
     *
     * @throws EngineException if a table does not exist, or the start is further back than the feed window
     */
    public Changefeed feed(FeedOptions options) {
        return new ShardFeed(this, options);
    }

    /**
     * {@link #feed(FeedOptions)} as {@code role}: it needs {@code SELECT} on every column of each table (M6 plan
     * A-16), and a table it may not see is absent. Row security on feeds is W5's.
     *
     * @throws EngineException if a table does not exist or the role may not see it
     * @throws dev.vexelray.knowledge.api.security.AccessDenied if it may not read one whole
     */
    public Changefeed feed(FeedOptions options, String role) {
        if (!role.equals(Role.OWNER)) {
            Access a = access(role, hlc.now());
            for (String name : new java.util.TreeSet<>(options.tables())) {
                Catalog.Table t = a.visible().table(name).orElseThrow(() -> new EngineException("no table " + name));
                a.require(dev.vexelray.knowledge.api.security.Action.SELECT, name,
                        t.def().columns().stream().map(dev.vexelray.knowledge.api.ColumnDef::name).toList());
                if (a.rowSecured(name)) {
                    // A feed sends the row after a change; filtering by it alone would never send the delete of a row
                    // that moved out of the role's view, which needs the row before (A-16, architecture.md §17).
                    throw a.denied("subscribe to " + name + ": row security on feeds is not built, and " + name
                            + "'s policies apply to it");
                }
            }
        }
        return feed(options);
    }

    /** The GC horizon: min(oldest open snapshot, now − R). Nothing at or above it is collected. */
    public Timestamp horizon() {
        Timestamp retained = hlc.current().plusMicros(-settings.retentionMicros());
        Map.Entry<Timestamp, Integer> oldest = snapshots.firstEntry();
        return oldest == null ? retained : Timestamp.min(oldest.getKey(), retained);
    }

    /** How many waits for an embedding version's coverage are open. */
    public int coverageWaits() {
        return coverages.waits();
    }

    /**
     * How many transactions are open: begun, and neither committed nor closed. Each holds back the horizon, so a server
     * shows with it that a lost client's are released (slice 5 plan §1 item 4).
     */
    public int openTransactions() {
        int n = 0;
        for (int each : snapshots.values()) {
            n += each;
        }
        return n;
    }

    /**
     * The wait {@code options} asks for before its snapshot is taken (slice 6 plan P-13): until the version it names is
     * covered to now, so that what was committed before this call has its vector. {@code null} if there is nothing to wait
     * for. A server, which must not wait on its thread, asks for it, then begins with options that no longer do.
     *
     * @throws EngineException if {@code role} may not begin such a transaction, or sees no such version
     */
    public CoverageWait covering(TxnOptions options, String role) {
        if (options.covering() == null) {
            return null;
        }
        Timestamp now = hlc.now();
        Access access = role.equals(Role.OWNER) ? null : access(role, now);
        if (access != null) {
            privileged(options, access);
        }
        String name = options.covering();
        EmbeddingDef space = space(access == null ? schema(now) : access.visible(), name).orElseThrow(() ->
                new EngineException(name.indexOf('@') >= 0 ? "no embedding " + name
                        : "no default version of embedding " + name));
        if (space.synchronous() && space.state() != EmbeddingState.RETIRED) {
            if (space.state() == EmbeddingState.BUILDING) {
                throw new EngineException("embedding " + space.key() + " is synchronous and still building: nothing says"
                        + " which of its entities have their vectors");
            }
            return null;                        // enforced by every commit
        }
        return coverages.await(space, now, false);
    }

    /**
     * The wait a schema change needs before it can be decided: whether the asynchronous version it makes active has been
     * filled (P-14). {@code null} if it needs none. {@link #ddl} waits for the same itself.
     */
    public CoverageWait filling(Ddl ddl, String role) {
        if (!(ddl instanceof Ddl.SetEmbeddingState(String key, EmbeddingState to)) || to == EmbeddingState.RETIRED) {
            return null;
        }
        Timestamp now = hlc.now();
        Access access = role.equals(Role.OWNER) ? null : access(role, now);
        EmbeddingDef space = schema(now).embedding(key).orElse(null);
        if (space == null || space.synchronous() || space.state() != EmbeddingState.BUILDING
                || access != null && !space.tables().stream().allMatch(access::owns)) {
            return null;
        }
        return coverages.await(space, now, true);
    }

    /** The version {@code name} names in {@code s}: by its key, as {@code doc@v1}, or by its base, the default one. */
    static Optional<EmbeddingDef> space(Catalog.Schema s, String name) {
        if (name.indexOf('@') >= 0) {
            return s.embedding(name);
        }
        return s.embeddings().values().stream()
                .filter(e -> e.base().equals(name) && e.state() == EmbeddingState.DEFAULT).findFirst();
    }

    /** Begins a transaction (slice 1 plan §7.5), as {@code $owner}, which may do everything (M6, A-12). */
    public Txn begin(TxnOptions options) {
        return begin(options, Role.OWNER);
    }

    /**
     * Refuses what {@code options} claims that the role does not hold (A-13): a trusted transaction or its own snapshot
     * needs {@code TRUSTED_CLOCK}, and a priority transaction {@code COMMIT_PRIORITY}.
     */
    static void privileged(TxnOptions options, Access access) {
        if ((options.trusted() || options.trustedSnapshot() != null)
                && !access.holds(dev.vexelray.knowledge.api.security.Privilege.TRUSTED_CLOCK)) {
            throw access.denied("begin a trusted transaction: it needs TRUSTED_CLOCK, without which it reads and"
                    + " commits at the engine's timestamps");
        }
        if (options.priority() && !access.holds(dev.vexelray.knowledge.api.security.Privilege.COMMIT_PRIORITY)) {
            throw access.denied("begin a priority transaction: it needs COMMIT_PRIORITY, since its claims stop every"
                    + " other write to what they cover");
        }
    }

    /**
     * Begins a transaction acting as {@code role} (M6 plan §6.4): its reads, writes and queries are checked against
     * the role's grants at its snapshot.
     *
     * @throws EngineException if there is no such role
     */
    public Txn begin(TxnOptions options, String role) {
        if (!role.equals(Role.OWNER)) {
            privileged(options, access(role));
        }
        CoverageWait covering = covering(options, role);
        if (covering != null) {
            String why = covering.get(settings.waitMillis());
            if (!why.isEmpty()) {
                throw new EngineException(why);
            }
        }
        Leader leading = leader();
        if (options.priority()) {
            return leading.priorities.begin(options, role);
        }
        Timestamp snapshot;
        if (options.trustedSnapshot() != null) {
            Timestamp now = hlc.now();
            Timestamp earliest = now.plusMicros(-settings.sequencer().deadlineMicros());
            Timestamp latest = now.plusMicros(settings.maxOffsetMicros());
            if (options.trustedSnapshot().isBefore(earliest) || options.trustedSnapshot().isAfter(latest)) {
                throw new EngineException("a trusted snapshot of " + options.trustedSnapshot() + " is outside ["
                        + earliest + ", " + latest + "]");
            }
            snapshot = options.trustedSnapshot();
        } else {
            snapshot = hlc.now();
        }
        return new Transaction(this, leading, options, snapshot, role, null);
    }

    /**
     * Begins a transaction at {@code snapshot}, a timestamp this shard has applied, such as a changefeed's watermark:
     * what a micro-commit validated at its sender's view is (slice 5 plan C-10). Unlike a trusted snapshot it needs no
     * trust, since it reads nothing not yet applied, and so moves no clock. A write of a claimed row is refused by its
     * commit, not by the call, so that one resent under a key already decided is answered as it was.
     *
     * @throws EngineException if {@code snapshot} is above the applied watermark, or further back than the deadline X
     */
    public Txn beginApplied(Timestamp snapshot) {
        return beginApplied(snapshot, Role.OWNER);
    }

    /** {@link #beginApplied(Timestamp)}, acting as {@code role}, as a micro-commit of a role's stream is; {@code null} for now. */
    public Txn beginApplied(Timestamp snapshot, String role) {
        Leader leading = leader();
        if (snapshot == null) {
            return new Transaction(this, leading, TxnOptions.snapshot(), hlc.now(), role, null).refusedAtCommit();
        }
        Timestamp applied = leading.sequencer.appliedWatermark();
        if (snapshot.isAfter(applied)) {
            throw new EngineException("a snapshot of " + snapshot + " is above what the shard has applied, " + applied);
        }
        Timestamp earliest = hlc.now().plusMicros(-settings.sequencer().deadlineMicros());
        if (snapshot.isBefore(earliest)) {
            throw new EngineException("a snapshot of " + snapshot + " is further back than the deadline allows, "
                    + earliest);
        }
        return new Transaction(this, leading, TxnOptions.snapshot(), snapshot, role, null).refusedAtCommit();
    }

    /** What {@link #priorities} lists {@code t} as, or -1 if it is no priority transaction. */
    public static long priority(Txn t) {
        return t instanceof Transaction x ? x.priority() : -1;
    }

    /** The open priority transactions, the first to begin first. */
    public List<dev.vexelray.knowledge.api.security.PriorityInfo> priorities() {
        return leader().priorities.list();
    }

    /**
     * Ends the priority transaction {@code id}, as {@code by} asked: its claims go, and its next call throws.
     *
     * @return whether this ended it; not if there is none, or it is committing
     */
    public boolean endPriority(long id, String by) {
        return leader().priorities.end(id, by);
    }

    /**
     * A statement's reads of a transaction this shard began, for the query executor: its next statement, at one
     * snapshot.
     *
     * @throws EngineException if the transaction is not one of a shard's, or has finished
     */
    public static QueryReads reads(Txn txn) {
        if (!(txn instanceof Transaction t)) {
            throw new EngineException("not a shard's transaction: " + txn);
        }
        return t.reads();
    }

    /** Applies a schema change in a transaction of its own, as {@code $owner}. */
    public Outcome ddl(Ddl ddl) {
        return ddl(ddl, Role.OWNER);
    }

    /**
     * Applies a schema change in a transaction of its own, as {@code role}: refused if the role may not make it
     * ({@link Ownership}). A table it creates is its own.
     *
     * @throws EngineException if the role may not make it, or it is invalid
     */
    public Outcome ddl(Ddl ddl, String role) {
        Timestamp at = hlc.now();
        Catalog.Schema schema = schema(at);
        Ownership.check(ddl, role.equals(Role.OWNER) ? null : access(role, at), schema);
        List<CommitRecord.Write> writes = new ArrayList<>();
        List<CompletableFuture<String>> builds = new ArrayList<>();
        // A graph and the tables it names must not change under each other: a drop guards $graph, a graph its tables.
        List<CommitRequest.ReadItem> guards = new ArrayList<>();
        switch (ddl) {
            case Ddl.CreateTable(TableDef def) -> {
                if (def.isSystem()) {
                    throw new EngineException("table " + def.name() + ": a name beginning with $ is the engine's");
                }
                if (schema.table(def.name()).isPresent()) {
                    throw new EngineException("table " + def.name() + " exists");
                }
                for (IndexDef i : def.allIndexes()) {
                    if (schema.index(i.name()).isPresent()) {
                        throw new EngineException("an index named " + i.name() + " exists");
                    }
                }
                List<String> problems = Registration.validate(def, n -> schema.table(n).map(Catalog.Table::def)
                        .orElse(null));
                if (!problems.isEmpty()) {
                    throw new EngineException(String.join("; ", problems));
                }
                int id = nextId(at);
                Catalog.Table t = created(id, def, role);
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, Catalog.tableKey(id), Catalog.encode(t)));
                writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                        Catalog.sequenceValue(id + objects(def))));
            }
            case Ddl.DropTable(String name) -> {
                Catalog.Table t = userTable(schema, name);
                guards.add(new CommitRequest.RangeRead(SystemObjects.EMBEDDING, new byte[0], null));
                List<String> spaces = schema.embeddingsOn(name);
                if (!spaces.isEmpty()) {
                    throw new EngineException("table " + name + " has embedding space " + String.join(", ", spaces)
                            + "; drop the space first");
                }
                for (Map.Entry<Catalog.Table, RefDef> e : schema.referencesTo(name)) {
                    if (e.getKey().id() != t.id()) {
                        throw new EngineException("table " + name + " is referenced by " + e.getKey().def().name()
                                + "." + e.getValue().column());
                    }
                }
                for (Catalog.Table x : schema.extensionsOf(name)) {
                    throw new EngineException("table " + name + " has extension " + x.def().name());
                }
                guards.add(new CommitRequest.RangeRead(SystemObjects.GRAPH, new byte[0], null));
                List<String> graphs = schema.graphsNaming(name);
                if (!graphs.isEmpty()) {
                    throw new EngineException("table " + name + " is named by graph " + String.join(", ", graphs));
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.TABLE, t.catalogKey()));
                SecurityChanges.dropTable(name, security(at), writes, guards);
            }
            case Ddl.AddColumn(String name, String column, ColumnType type) -> {
                Catalog.Table t = userTable(schema, name);
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(t.changed(t.def().withColumn(column, type), t.indexIds(), t.building()))));
            }
            case Ddl.AddIndex(String name, IndexDef index) -> {
                Catalog.Table t = userTable(schema, name);
                if (schema.index(index.name()).isPresent()) {
                    throw new EngineException("an index named " + index.name() + " exists");
                }
                TableDef def;
                try {
                    def = t.def().withIndex(index);
                } catch (IllegalArgumentException e) {
                    throw new EngineException(e.getMessage(), e);
                }
                int id = nextId(at);
                List<Integer> ids = new ArrayList<>();
                for (IndexDef i : def.allIndexes()) {
                    ids.add(i.name().equals(index.name()) ? id : t.indexId(i.name()));
                }
                List<String> building = new ArrayList<>(t.building());
                building.add(index.name());
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(t.changed(def, ids, building))));
                writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                        Catalog.sequenceValue(id + 1)));
                builds.add(leader().builder.expect(t.id(), index.name()));
            }
            case Ddl.AddCheck(String name, CheckDef check) -> {
                Catalog.Table t = userTable(schema, name);
                TableDef def;
                try {
                    def = t.def().withCheck(check);
                } catch (IllegalArgumentException e) {
                    throw new EngineException(e.getMessage(), e);
                }
                List<String> problems = Registration.validate(def, n -> schema.table(n).map(Catalog.Table::def)
                        .orElse(null));
                if (!problems.isEmpty()) {
                    throw new EngineException(String.join("; ", problems));
                }
                List<String> building = new ArrayList<>(t.building());
                building.add(check.name());
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(t.changed(def, t.indexIds(), building))));
                builds.add(leader().builder.expect(t.id(), check.name()));
            }
            case Ddl.CreateGraph(GraphDef graph) -> {
                if (schema.graph(graph.name()).isPresent()) {
                    throw new EngineException("graph " + graph.name() + " exists");
                }
                List<String> problems = Registration.validate(graph, n -> schema.table(n).map(Catalog.Table::def)
                        .orElse(null));
                if (!problems.isEmpty()) {
                    throw new EngineException(String.join("; ", problems));
                }
                writes.add(new CommitRecord.Write(SystemObjects.GRAPH, Catalog.graphKey(graph.name()),
                        Catalog.encodeGraph(graph)));
                guards.addAll(tableGuards(graph, schema, Map.of()));
            }
            case Ddl.DropGraph(String name) -> {
                if (schema.graph(name).isEmpty()) {
                    throw new EngineException("no graph " + name);
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.GRAPH, Catalog.graphKey(name)));
            }
            case Ddl.CreateEmbedding(EmbeddingDef space) -> {
                if (schema.embedding(space.key()).isPresent()) {
                    throw new EngineException("embedding " + space.key() + " exists");
                }
                List<String> problems = Registration.validate(space, n -> schema.table(n).map(Catalog.Table::def)
                        .orElse(null));
                creationState(space).ifPresent(problems::add);
                problems.addAll(indexProblems(space));
                if (!problems.isEmpty()) {
                    throw new EngineException(String.join("; ", problems));
                }
                if (space.state() == EmbeddingState.ACTIVE) {
                    String unready = unready(space, schema, at, guards);
                    if (unready != null) {
                        return new Outcome.ConstraintViolated(unready);
                    }
                    touch(space, schema, Map.of(), writes);
                }
                int next = nextId(at);
                for (String table : space.tables()) {
                    if (schema.table(space.storage(table)).isPresent()) {
                        throw new EngineException("table " + space.storage(table) + " exists");
                    }
                    TableDef def = space.storageTable(table);
                    Catalog.Table t = created(next, def, role);
                    next += objects(def);
                    writes.add(new CommitRecord.Write(SystemObjects.TABLE, Catalog.tableKey(t.id()), Catalog.encode(t)));
                }
                if (next > Id.MAX_CLASSIFIER) {
                    throw new EngineException("no catalog ids left");
                }
                writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                        Catalog.sequenceValue(next)));
                writes.add(new CommitRecord.Write(SystemObjects.EMBEDDING, Catalog.embeddingKey(space.key()),
                        Catalog.encodeEmbedding(space)));
                guards.addAll(tableGuards(space.tables(), schema, Map.of()));
            }
            case Ddl.DropEmbedding(String key) -> {
                EmbeddingDef space = schema.embedding(key).orElseThrow(() -> new EngineException("no embedding "
                        + key));
                writes.add(CommitRecord.Write.delete(SystemObjects.EMBEDDING, Catalog.embeddingKey(key)));
                for (String table : space.tables()) {
                    schema.table(space.storage(table)).ifPresent(t ->
                            writes.add(CommitRecord.Write.delete(SystemObjects.TABLE, t.catalogKey())));
                }
            }
            case Ddl.SetEmbeddingState(String key, EmbeddingState to) -> {
                EmbeddingDef space = schema.embedding(key).orElseThrow(() -> new EngineException("no embedding "
                        + key));
                EmbeddingState from = space.state();
                if (from == to) {
                    return new Outcome.Committed(at);
                }
                if (!moves(from, to)) {
                    throw new EngineException("embedding " + key + " cannot go from " + from + " to " + to);
                }
                // Two switches of one base's default must not both commit: each guards every space.
                guards.add(new CommitRequest.RangeRead(SystemObjects.EMBEDDING, new byte[0], null));
                if (from == EmbeddingState.BUILDING && to != EmbeddingState.RETIRED) {
                    // An asynchronous version only has to have been filled once, and guards nothing (P-14).
                    String unready = space.synchronous() ? unready(space, schema, at, guards)
                            : coverages.unfilled(space, at);
                    if (unready != null) {
                        return new Outcome.ConstraintViolated(unready);
                    }
                    touch(space, schema, Map.of(), writes);
                }
                if (to == EmbeddingState.DEFAULT) {
                    for (EmbeddingDef other : schema.embeddings().values()) {
                        if (other.base().equals(space.base()) && other.state() == EmbeddingState.DEFAULT) {
                            writes.add(new CommitRecord.Write(SystemObjects.EMBEDDING, Catalog.embeddingKey(
                                    other.key()), Catalog.encodeEmbedding(other.withState(EmbeddingState.ACTIVE))));
                        }
                    }
                }
                writes.add(new CommitRecord.Write(SystemObjects.EMBEDDING, Catalog.embeddingKey(key),
                        Catalog.encodeEmbedding(space.withState(to))));
            }
        }
        return built(decide(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false,
                writes, guards, List.of(), List.of())), builds);
    }

    /**
     * The life cycle's moves (slice 4 plan §4): out of {@code BUILDING} to any later state; between {@code ACTIVE} and
     * {@code DEFAULT}; to {@code RETIRED} from any. Nothing goes back to {@code BUILDING}, and nothing leaves
     * {@code RETIRED}: a retired version is dropped, and a new one has a new key.
     */
    private static boolean moves(EmbeddingState from, EmbeddingState to) {
        return from != EmbeddingState.RETIRED && to != EmbeddingState.BUILDING;
    }

    /** What is wrong with a space's vector indexes: a kind no plugin has, or what its plugin refuses (§17 Q25). */
    private List<String> indexProblems(EmbeddingDef space) {
        List<String> out = new ArrayList<>();
        for (EmbeddingDef.VectorIndex v : space.indexes()) {
            Optional<dev.vexelray.knowledge.vector.VectorIndexPlugin> p = settings.vectorIndexes().get(v.kind());
            if (p.isEmpty()) {
                out.add("embedding " + space.key() + ": no vector index plugin of kind " + v.kind() + "; this shard has "
                        + settings.vectorIndexes().kinds());
            } else {
                p.get().validate(space, v).forEach(x -> out.add("embedding " + space.key() + ": " + x));
            }
        }
        return out;
    }

    /** Why a new space may not start in its declared state: only {@code BUILDING} and {@code ACTIVE} are declared. */
    private static Optional<String> creationState(EmbeddingDef space) {
        return space.state() == EmbeddingState.BUILDING || space.state() == EmbeddingState.ACTIVE ? Optional.empty()
                : Optional.of("embedding " + space.key() + " is created BUILDING or ACTIVE, not " + space.state()
                        + "; set its state after");
    }

    /**
     * Why {@code space} cannot be active at {@code at} (slice 4 plan §7.2): the first entity of its tables, in storage
     * order, without a vector, or whose vector is stale; {@code null} if every one has a current vector. Each entity
     * table and vector table read is guarded, so a write after {@code at} that could change the answer refuses the
     * commit. A table not yet stored is empty.
     */
    private String unready(EmbeddingDef space, Catalog.Schema schema, Timestamp at,
                           List<CommitRequest.ReadItem> guards) {
        for (String name : space.tables()) {
            Catalog.Table t = schema.table(name).orElse(null);
            if (t == null) {
                continue;
            }
            Catalog.Table v = schema.table(space.storage(name)).orElse(null);
            java.util.TreeMap<byte[], byte[]> vectors = v == null ? new java.util.TreeMap<>(java.util.Arrays::compareUnsigned)
                    : scanAll(v, at, guards);
            for (Map.Entry<byte[], byte[]> e : scanAll(t, at, guards).entrySet()) {
                Object id = Keys.decode(e.getKey()).getLast();
                byte[] vector = vectors.get(e.getKey());
                if (vector == null) {
                    return "embedding " + space.key() + " cannot be active: " + name + " " + id + " has no vector";
                }
                Row row = decode(t, e.getValue());
                if (!Vectors.current(space, t.def(), row, decode(v, vector))) {
                    return "embedding " + space.key() + " cannot be active: the vector of " + name + " " + id
                            + " is stale";
                }
            }
        }
        return null;
    }

    /** Every row of {@code t} at {@code at} by storage key, the range guarded. */
    private java.util.TreeMap<byte[], byte[]> scanAll(Catalog.Table t, Timestamp at,
                                                      List<CommitRequest.ReadItem> guards) {
        CommitRequest.RangeRead read = new CommitRequest.RangeRead(t.id(), new byte[0], null);
        serve(read, at);
        guards.add(read);
        java.util.TreeMap<byte[], byte[]> out = new java.util.TreeMap<>(java.util.Arrays::compareUnsigned);
        try (VersionStore.Cursor c = store.scan(t.id(), new byte[0], null, at)) {
            while (c.next()) {
                out.put(c.key(), c.value());
            }
        } catch (IOException e) {
            throw new EngineException("scanning " + t.def().name(), e);
        }
        return out;
    }

    static Row decode(Catalog.Table t, byte[] value) {
        try {
            return RowCodec.decode(t.def().types(), value);
        } catch (MalformedException e) {
            throw new EngineException("a row of " + t.def().name() + " is damaged: " + e.getMessage(), e);
        }
    }

    /**
     * Rewrites, unchanged, the catalog rows of the stored tables a synchronous space applies to, except those being
     * written anyway, as the space becomes enforced. A transaction writing one of them guards its catalog row, so one
     * that began before cannot commit an entity without its vector after (slice 4 plan §7.3).
     */
    private static void touch(EmbeddingDef space, Catalog.Schema schema, Map<String, TableDef> writing,
                              List<CommitRecord.Write> writes) {
        if (!space.synchronous()) {
            return;
        }
        for (String name : space.tables()) {
            if (!writing.containsKey(name)) {
                schema.table(name).ifPresent(t -> writes.add(new CommitRecord.Write(SystemObjects.TABLE,
                        t.catalogKey(), Catalog.encode(t))));
            }
        }
    }

    /** The user table {@code name}: refused if it does not exist, or is a system table, which only the engine changes. */
    private static Catalog.Table userTable(Catalog.Schema schema, String name) {
        Catalog.Table t = table(schema, name);
        if (t.def().isSystem()) {
            throw new EngineException("table " + name + " is the engine's; change its embedding space instead");
        }
        return t;
    }

    /** Guards on the {@code $table} rows of the stored tables a graph names, except those being written. */
    private static List<CommitRequest.ReadItem> tableGuards(GraphDef graph, Catalog.Schema schema,
                                                            Map<String, TableDef> writing) {
        java.util.Set<String> tables = new java.util.TreeSet<>(graph.nodes());
        graph.labels().forEach(l -> tables.add(l.table()));
        return tableGuards(tables, schema, writing);
    }

    /** Guards on the {@code $table} rows of the stored tables among {@code tables}, except those being written. */
    private static List<CommitRequest.ReadItem> tableGuards(java.util.Collection<String> tables, Catalog.Schema schema,
                                                            Map<String, TableDef> writing) {
        List<CommitRequest.ReadItem> out = new ArrayList<>();
        for (String t : tables) {
            if (!writing.containsKey(t)) {
                schema.table(t).ifPresent(x -> out.add(new CommitRequest.KeyRead(SystemObjects.TABLE, x.catalogKey())));
            }
        }
        return out;
    }

    private int nextId(Timestamp at) {
        awaitApplied(at);               // $sequence is not served: the commit writes it, so it conflicts if it changed
        int id;
        try {
            id = catalog.nextId(at);
        } catch (IOException e) {
            throw new EngineException("reading $sequence", e);
        }
        if (id > Id.MAX_CLASSIFIER) {
            throw new EngineException("no catalog ids left");
        }
        return id;
    }

    /**
     * A new table with catalog id {@code id}. Its indexes take the ids after it: a table's id is its rows'
     * classifier, an index's is only its object id in the store.
     */
    private static Catalog.Table created(int id, TableDef def, String owner) {
        List<Integer> indexIds = new ArrayList<>();
        for (int k = 1; k <= def.allIndexes().size(); k++) {
            indexIds.add(id + k);
        }
        return new Catalog.Table(id, def, indexIds, def.hierarchical() ? id + 1 + indexIds.size() : 0, List.of(), owner,
                false);
    }

    /** How many catalog ids a new table takes: its own, one per index, and its ID index if it is hierarchical. */
    private static int objects(TableDef def) {
        return 1 + def.allIndexes().size() + (def.hierarchical() ? 1 : 0);
    }

    /**
     * Registers entity types (slice 2 plan §7.3), and graphs (slice 3 plan §7.3), in one schema transaction. New tables are created with their indexes
     * public, since they are empty. A compatible change to an existing table is applied; a new index or check on it is
     * added as building and built online by the {@link IndexBuilder} (§7.7), and this waits for those builds. A build
     * the stored rows fail (a unique index they break, a check they fail) is dropped again, and the registration ends
     * {@code ConstraintViolated}, with the types not registered.
     */
    public Outcome register(Schema schema) {
        return register(schema, Role.OWNER);
    }

    /** Lets transactions read and write {@code schema}'s types, registered already, changing nothing stored (M6). */
    public void use(Schema schema) {
        registry.add(List.copyOf(schema.types()), List.copyOf(schema.extensions()));
    }

    /** {@link #register(Schema)} as {@code role}, which {@link Ownership} says what it may change. */
    public Outcome register(Schema schema, String role) {
        List<EntityType<?>> types = List.copyOf(schema.types());
        List<ExtensionType<?, ?>> extensions = List.copyOf(schema.extensions());
        Outcome outcome = register(Definitions.of(schema), role);
        if (outcome.committed()) {
            registry.add(types, extensions);
        }
        return outcome;
    }

    /**
     * Registers definitions as data (slice 5 plan C-13): everything {@link #register(Schema)} does but keep the
     * codecs, which are code and stay with whoever holds the schema. Its checks take definitions only. What a server
     * runs for a client.
     */
    public Outcome register(Definitions definitions) {
        return register(definitions, Role.OWNER);
    }

    /**
     * {@link #register(Definitions)} as {@code role} ({@link Ownership}): it may not register a table that exists and it
     * may not see, change a table it does not own, or change a graph or space over tables it does not own, except
     * those it creates now. What it creates is its own.
     */
    public Outcome register(Definitions definitions, String role) {
        List<GraphDef> graphs = definitions.graphs();
        List<EmbeddingDef> spaces = definitions.embeddings();
        List<TableDef> defs = definitions.tables();
        for (TableDef d : defs) {
            if (d.isSystem()) {
                throw new EngineException("cannot register: table " + d.name() + ": a name beginning with $ is the "
                        + "engine's");
            }
        }
        Timestamp at = hlc.now();
        Catalog.Schema s = schema(at);
        Access access = role.equals(Role.OWNER) ? null : access(role, at);
        Ownership.registering(defs, access, s);
        List<String> problems = new ArrayList<>();
        Map<String, TableDef> changed = new LinkedHashMap<>();
        java.util.Set<String> tables = new java.util.HashSet<>();
        for (TableDef generated : defs) {
            if (!tables.add(generated.name())) {
                problems.add("two types have table " + generated.name());
                continue;
            }
            Optional<Catalog.Table> existing = s.table(generated.name());
            if (existing.isEmpty()) {
                changed.put(generated.name(), generated);
            } else {
                TableDef merged = Registration.merge(existing.get().def(), generated, problems);
                if (!merged.equals(existing.get().def())) {
                    changed.put(generated.name(), merged);
                }
            }
        }
        for (TableDef def : changed.values()) {
            problems.addAll(Registration.validate(def, n -> changed.containsKey(n) ? changed.get(n)
                    : s.table(n).map(Catalog.Table::def).orElse(null)));
            for (IndexDef i : def.allIndexes()) {
                s.index(i.name()).filter(e -> !e.getKey().def().name().equals(def.name())).ifPresent(e ->
                        problems.add("index " + i.name() + " of " + def.name() + ": " + e.getKey().def().name()
                                + " has an index of that name"));
            }
        }
        // Graphs hold no data: a new or changed one is written whole (slice 3 plan §4).
        List<GraphDef> changedGraphs = new ArrayList<>();
        java.util.Set<String> graphNames = new java.util.HashSet<>();
        for (GraphDef g : graphs) {
            if (!graphNames.add(g.name())) {
                problems.add("two graphs are named " + g.name());
                continue;
            }
            problems.addAll(Registration.validate(g, n -> changed.containsKey(n) ? changed.get(n)
                    : s.table(n).map(Catalog.Table::def).orElse(null)));
            if (!s.graph(g.name()).equals(Optional.of(g))) {
                changedGraphs.add(g);
            }
        }
        // Embedding spaces (slice 4 plan §7.2): a new one gets its vector tables; a stored one may change only its
        // indexes and threshold, and keeps its state.
        List<EmbeddingDef> changedSpaces = new ArrayList<>();
        java.util.Set<String> keys = new java.util.HashSet<>();
        Map<String, TableDef> userTables = new LinkedHashMap<>(changed);
        for (EmbeddingDef e : spaces) {
            if (!keys.add(e.key())) {
                problems.add("two embedding spaces have key " + e.key());
                continue;
            }
            problems.addAll(Registration.validate(e, n -> userTables.containsKey(n) ? userTables.get(n)
                    : s.table(n).map(Catalog.Table::def).orElse(null)));
            problems.addAll(indexProblems(e));
            Optional<EmbeddingDef> stored = s.embedding(e.key());
            if (stored.isEmpty()) {
                creationState(e).ifPresent(problems::add);
                changedSpaces.add(e);
                for (String table : e.tables()) {
                    if (s.table(e.storage(table)).isEmpty()) {
                        changed.put(e.storage(table), e.storageTable(table));
                    }
                }
            } else {
                problems.addAll(Registration.compare(stored.get(), e));
                EmbeddingDef kept = e.withState(stored.get().state());
                if (!kept.equals(stored.get())) {
                    changedSpaces.add(kept);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new EngineException("cannot register: " + String.join("; ", problems));
        }
        Ownership.registered(changed.values(), changedGraphs, changedSpaces, access, s);
        List<CommitRecord.Write> writes = new ArrayList<>();
        List<CommitRequest.ReadItem> guards = new ArrayList<>();
        for (GraphDef g : changedGraphs) {
            writes.add(new CommitRecord.Write(SystemObjects.GRAPH, Catalog.graphKey(g.name()), Catalog.encodeGraph(g)));
            guards.addAll(tableGuards(g, s, changed));
        }
        for (EmbeddingDef e : changedSpaces) {
            writes.add(new CommitRecord.Write(SystemObjects.EMBEDDING, Catalog.embeddingKey(e.key()),
                    Catalog.encodeEmbedding(e)));
            guards.addAll(tableGuards(e.tables(), s, changed));
            if (s.embedding(e.key()).isEmpty() && e.state() == EmbeddingState.ACTIVE) {
                // A new active space over tables that hold rows needs their vectors first (§7.2).
                String unready = unready(e, s, at, guards);
                if (unready != null) {
                    return new Outcome.ConstraintViolated("cannot register: " + unready);
                }
                touch(e, s, changed, writes);
            }
        }
        List<CompletableFuture<String>> builds = new ArrayList<>();
        int first = changed.isEmpty() ? 0 : nextId(at);
        int next = first;
        for (TableDef def : changed.values()) {
            Optional<Catalog.Table> existing = s.table(def.name());
            Catalog.Table t;
            if (existing.isEmpty()) {
                t = created(next, def, role);
                next += objects(def);
            } else {
                Catalog.Table old = existing.get();
                List<Integer> ids = new ArrayList<>();
                for (IndexDef i : def.allIndexes()) {
                    int id = old.indexId(i.name());
                    ids.add(id >= 0 ? id : next++);
                }
                // New declared indexes and checks are built online; a new reverse index is of a new column, all null.
                List<String> building = new ArrayList<>(old.building());
                for (IndexDef i : def.indexes()) {
                    if (old.indexId(i.name()) < 0) {
                        building.add(i.name());
                    }
                }
                for (CheckDef k : def.checks()) {
                    if (old.def().checks().stream().noneMatch(o -> o.name().equals(k.name()))) {
                        building.add(k.name());
                    }
                }
                t = old.changed(def, ids, building);
                for (String name : building) {
                    if (!old.isBuilding(name)) {
                        builds.add(leader().builder.expect(old.id(), name));
                    }
                }
            }
            if (next > Id.MAX_CLASSIFIER) {
                leader().builder.forget(builds);
                throw new EngineException("no catalog ids left");
            }
            writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(), Catalog.encode(t)));
        }
        if (next != first) {
            writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                    Catalog.sequenceValue(next)));
        }
        Outcome outcome = writes.isEmpty() ? new Outcome.Committed(at)
                : decide(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false, writes,
                        guards, List.of(), List.of()));
        return built(outcome, builds);
    }

    /**
     * {@code outcome}, the schema change that started {@code builds}, once they have finished: the first failure if one
     * failed.
     */
    private Outcome built(Outcome outcome, List<CompletableFuture<String>> builds) {
        if (!outcome.committed()) {
            leader().builder.forget(builds);
            return outcome;
        }
        for (CompletableFuture<String> b : builds) {
            String failure;
            try {
                failure = b.get(settings.waitMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EngineException("interrupted waiting for an online build", e);
            } catch (ExecutionException | TimeoutException e) {
                if (e.getCause() instanceof NotLeader n) {
                    throw n;
                }
                throw new EngineException("an online build has not finished: " + e, e);
            }
            if (failure != null) {
                return new Outcome.ConstraintViolated(failure);
            }
        }
        return outcome;
    }

    /** A table's check constraint, compiled. */
    record NamedCheck(String name, Compiled check) {
    }

    /** The checks of {@code table}, compiled once per definition. */
    List<NamedCheck> checks(Catalog.Table table) {
        if (table.def().checks().isEmpty()) {
            return List.of();
        }
        return compiledChecks.computeIfAbsent(table.def(), def -> {
            List<NamedCheck> out = new ArrayList<>();
            for (CheckDef k : def.checks()) {
                try {
                    out.add(new NamedCheck(k.name(), Compiler.predicate(Catalog.checkExpr(k), Registration.scope(def))));
                } catch (ExprException | IllegalArgumentException e) {
                    throw new EngineException("check " + def.name() + "." + k.name() + ": " + e.getMessage(), e);
                }
            }
            return List.copyOf(out);
        });
    }

    /**
     * The indexes of {@code table}, as the settings' plugins make them (slice R plan §6.3). An index definition names
     * no kind yet, so each is of {@link IndexPlugins#DEFAULT_KIND}.
     */
    List<SecondaryIndex> indexes(Catalog.Table table) {
        List<SecondaryIndex> out = new ArrayList<>();
        List<IndexDef> all = table.def().allIndexes();
        if (all.isEmpty()) {
            return out;
        }
        IndexPlugin plugin = settings.indexes().get(IndexPlugins.DEFAULT_KIND).orElseThrow(() ->
                new EngineException("no index plugin of kind " + IndexPlugins.DEFAULT_KIND + "; this shard has "
                        + settings.indexes().kinds()));
        for (int i = 0; i < all.size(); i++) {
            out.add(plugin.create(table.indexIds().get(i), all.get(i), table.def(), this::watermark));
        }
        return out;
    }

    /** The graph's definition now. */
    public Optional<GraphDef> graph(String name) {
        return schema(hlc.now()).graph(name);
    }

    /** The embedding space's definition now, in its state now. */
    public Optional<EmbeddingDef> embedding(String key) {
        return schema(hlc.now()).embedding(key);
    }

    /**
     * How far the asynchronous version {@code key} is filled (architecture.md §5.5), if {@code role} may see it.
     *
     * @throws EngineException if there is no such version, or it is synchronous or retired
     */
    public dev.vexelray.knowledge.api.vector.CoverageInfo coverage(String key, String role) {
        Timestamp now = hlc.now();
        Catalog.Schema schema = role.equals(Role.OWNER) ? schema(now) : access(role, now).visible();
        return coverages.info(schema.embedding(key).orElseThrow(() -> new EngineException("no embedding " + key)));
    }

    /** Embedding work for {@code role}: {@link dev.vexelray.knowledge.api.Engine#take}. */
    public List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String key, int n, String role) {
        return take(key, n, role, Long.MAX_VALUE);
    }

    /** {@link #take(String, int, String)}, stopping once the sources handed out pass {@code bytes}. */
    public List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String key, int n, String role, long bytes) {
        return coverages.take(key, n, role, bytes);
    }

    /** Applies one write of a micro-commit to {@code t}, a transaction {@link #beginApplied} began. */
    public static void write(Txn t, dev.vexelray.knowledge.api.Write w) {
        if (w.deletes()) {
            t.delete(w.table(), w.id());
        } else if (w.vector() == null) {
            t.update(w.table(), w.id(), w.row());
        } else if (t instanceof Transaction x) {
            x.embed(w.table(), w.id(), w.vector());
        } else {
            throw new EngineException("not a shard's transaction: " + t);
        }
    }

    /** The table's definition now. */
    public Optional<TableDef> table(String name) {
        return schema(hlc.now()).table(name).map(Catalog.Table::def);
    }

    /**
     * The table whose rows' IDs carry {@code classifier}, now: how a client that holds only an entity's ID finds its
     * table (slice 5 plan W2). A classifier is a table's catalog id, never given to another table.
     */
    public Optional<TableDef> tableOf(int classifier) {
        return Optional.ofNullable(schema(hlc.now()).byId().get(classifier)).map(Catalog.Table::def);
    }

    /**
     * The table that holds the secondary index named {@code index}, now: what a client reads an index scan's rows,
     * and encodes its range, by (slice 5 plan W2).
     */
    public Optional<TableDef> tableOfIndex(String index) {
        return schema(hlc.now()).index(index).map(e -> e.getKey().def());
    }

    /**
     * An idempotency key widened with the role that commits under it (A-17, §6.8): a role's key is its name, a 0 byte,
     * then the client's key, so one role's key is never another's, and none can learn another's outcome or block its
     * resends. A name holds no 0 byte. {@code $owner}'s keys stay as they were before M6, so a resend across the
     * upgrade is still known; the owner holds {@code ADMIN}, and is not kept from anything.
     */
    static byte[] widen(String role, byte[] key) {
        if (key == null || role.equals(Role.OWNER)) {
            return key;
        }
        byte[] name = role.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] wide = new byte[name.length + 1 + key.length];
        System.arraycopy(name, 0, wide, 0, name.length);
        System.arraycopy(key, 0, wide, name.length + 1, key.length);
        return wide;
    }

    /**
     * Settles the idempotency key {@code key} (slice 5 plan C-6): the first outcome decided under it, or none, in
     * which case the key is now decided, as not applied. A client resends a commit whose outcome a lost link took this
     * way, since the transaction itself went with the link's session.
     *
     * <p>It is an ordinary commit, of nothing, under the key and at the snapshot {@link Timestamp#ZERO}, so the
     * commit protocol is unchanged: the sequencer answers it as a duplicate if the key was decided within the window
     * (the model's {@code resubmit}), and otherwise refuses it as past its deadline and records the key with that
     * outcome. A commit under the key still on its way, sent before the link was lost, is then answered as its
     * duplicate and applies nothing. Whichever the sequencer decides first is the only one applied, if either is.
     *
     * <p>Past the idempotency window a key is forgotten, so a commit decided that long ago would be reported as not
     * applied: the caller does not settle a commit that old.
     *
     * @return the first outcome under the key; empty if nothing had been decided under it
     * @throws EngineException if the key is empty
     */
    public CompletableFuture<Optional<Outcome>> settle(byte[] key) {
        return settle(key, Role.OWNER);
    }

    /**
     * {@link #settle(byte[])} of a key {@code role} committed under: another role's key of the same bytes is another
     * key, so this answers nothing of it (A-17).
     */
    public CompletableFuture<Optional<Outcome>> settle(byte[] key, String role) {
        if (key == null || key.length == 0) {
            throw new EngineException("only a commit with an idempotency key can be settled");
        }
        CommitRequest nothing = new CommitRequest(nextTxnId(), widen(role, key), Timestamp.ZERO, hlc.current(), false,
                false,
                List.of(), List.of(), List.of(), List.of());
        return leader().sequencer.submit(nothing).thenApply(o -> o instanceof Outcome.Duplicate d
                ? Optional.of(d.original()) : Optional.<Outcome>empty());
    }

    /** {@link #settle(byte[], String)}, waited for. */
    public Optional<Outcome> settled(byte[] key, String role) {
        return waited(settle(key, role));
    }

    /**
     * {@code count} new IDs for rows of {@code table}, allocated now as an insert allocates one (slice 5 plan C-11): a
     * block a client takes its inserts and new references from. One not used is a gap, as an abort's is.
     *
     * @throws EngineException if there is no such table, it is an extension's, or the count is not 1 to 65,536
     */
    public List<Id> ids(String table, int count) {
        if (count < 1 || count > 1 << 16) {
            throw new EngineException("a block of " + count + " IDs; 1 to 65536");
        }
        Catalog.Table t = schema(hlc.now()).table(table)
                .orElseThrow(() -> new EngineException("table " + table + " does not exist"));
        if (t.def().extensionOf() != null) {
            throw new EngineException(table + " is an extension: its rows have their base's IDs, from "
                    + t.def().extensionOf());
        }
        List<Id> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(leader().generator.next(t.id()));
        }
        return out;
    }

    // ---- for transactions ----

    long nextTxnId() {
        return txnIds.incrementAndGet();
    }

    /**
     * Waits until a read of {@code item} at {@code at} may be served, then records it in the timestamp cache. It says
     * nothing of any other item: commits that write those may still be in flight.
     */
    void serve(CommitRequest.ReadItem item, Timestamp at) {
        await(item, at);
    }

    /** Waits until everything at or below {@code at} is applied, for a read of what is not served by name. */
    void awaitApplied(Timestamp at) {
        await(null, at);
    }

    private void await(CommitRequest.ReadItem item, Timestamp at) {
        try {
            if (item == null) {
                leader().sequencer.awaitApplied(at, settings.waitMillis(), TimeUnit.MILLISECONDS);
            } else {
                leader().sequencer.serve(item, at, settings.waitMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting to read at " + at, e);
        } catch (TimeoutException | ClockOffsetException e) {
            throw new EngineException("cannot read at " + at + ": " + e.getMessage(), e);
        }
    }

    /** The schema at {@code at}, waiting for any commit in flight that changes it, and for no other. */
    Catalog.Schema schema(Timestamp at) {
        serve(new CommitRequest.RangeRead(SystemObjects.TABLE, new byte[0], null), at);
        serve(new CommitRequest.RangeRead(SystemObjects.GRAPH, new byte[0], null), at);
        serve(new CommitRequest.RangeRead(SystemObjects.EMBEDDING, new byte[0], null), at);
        try {
            return catalog.at(at);
        } catch (IOException e) {
            throw new EngineException("reading the catalog at " + at, e);
        }
    }

    /** Roles, memberships, grants and policies at {@code at}, waiting as {@link #schema} does (M6 plan §6.1). */
    SecurityCatalog.State security(Timestamp at) {
        for (int object : SecurityCatalog.OBJECTS) {
            serve(new CommitRequest.RangeRead(object, new byte[0], null), at);
        }
        try {
            return security.at(at);
        } catch (IOException e) {
            throw new EngineException("reading roles and grants at " + at, e);
        }
    }

    /**
     * What {@code role} may do at {@code at} (M6 plan §6.1, A-15): its roles, privileges, grants and policies at that
     * snapshot.
     *
     * @throws EngineException if there is no such role at {@code at}
     */
    /** What {@code role} may do now. */
    public Access access(String role) {
        return access(role, hlc.now());
    }

    public Access access(String role, Timestamp at) {
        Catalog.Schema schema = schema(at);
        SecurityCatalog.State state = security(at);
        List<Object> key = List.of(role, new Identity(schema), new Identity(state));
        synchronized (accesses) {
            Access cached = accesses.get(key);
            if (cached != null) {
                return cached;
            }
        }
        Access a = Access.of(role, schema, state);
        synchronized (accesses) {
            accesses.put(key, a);
        }
        return a;
    }

    /** An object compared by identity: a cached schema or security state, which is one object per version. */
    private record Identity(Object of) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Identity i && i.of == of;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(of);
        }
    }

    /**
     * Makes a change to roles, grants or policies as {@code role}, in a transaction of its own (M6 plan §6.1).
     *
     * @return how it ended: committed, also when it changes nothing; or a conflict with a concurrent change
     * @throws EngineException if {@code role} may not make it, or it is not valid
     */
    public Outcome secure(dev.vexelray.knowledge.api.security.SecurityChange change, String role) {
        Timestamp at = hlc.now();
        SecurityChanges.Credentials credentials = new SecurityChanges.Credentials() {
            @Override
            public List<CredentialCatalog.Token> tokens() {
                return Shard.this.tokens(at);
            }

            @Override
            public boolean hasPassword(String r) {
                return password(r, at).isPresent();
            }
        };
        SecurityChanges.Planned p;
        try {
            p = SecurityChanges.plan(change, access(role, at), schema(at), security(at), credentials, at.wallMicros());
        } catch (EngineException e) {
            audit.record(role, null, dev.vexelray.knowledge.api.security.SecurityEvent.CHANGE_REFUSED,
                    SecurityAudit.describe(change) + ": " + e.getMessage());
            throw e;
        }
        if (p.writes() == null || p.writes().isEmpty()) {
            return new Outcome.Committed(at);
        }
        // The change's record in its own commit, so the two are durable together (A-14).
        List<CommitRecord.Write> writes = new ArrayList<>(p.writes());
        writes.add(audit.row(role, null, dev.vexelray.knowledge.api.security.SecurityEvent.CHANGE,
                SecurityAudit.describe(change)));
        return decide(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false,
                writes, p.guards(), List.of(), List.of()));
    }

    /** The security audit (A-14): where logins and uses of privileges are recorded, and what reads it. */
    public SecurityAudit audit() {
        return audit;
    }

    // ---- credentials (M6 plan §6.1, A-9): read only by knowledge-shard's verifiers ----

    /** {@code role}'s password verifier now, if it has one. */
    public Optional<dev.vexelray.knowledge.api.security.ScramVerifier> password(String role) {
        return password(role, hlc.now());
    }

    Optional<dev.vexelray.knowledge.api.security.ScramVerifier> password(String role, Timestamp at) {
        serve(new CommitRequest.KeyRead(SystemObjects.CREDENTIAL, CredentialCatalog.passwordKey(role)), at);
        try {
            return CredentialCatalog.password(store, role, at);
        } catch (IOException e) {
            throw new EngineException("reading a password at " + at, e);
        }
    }

    /** The token {@code id} now, if it exists, expired or not. */
    public Optional<CredentialCatalog.Token> token(String id) {
        Timestamp at = hlc.now();
        serve(new CommitRequest.KeyRead(SystemObjects.CREDENTIAL, CredentialCatalog.tokenKey(id)), at);
        try {
            return CredentialCatalog.token(store, id, at);
        } catch (IOException e) {
            throw new EngineException("reading a token at " + at, e);
        }
    }

    /** Every token now, by id. */
    public List<CredentialCatalog.Token> tokens() {
        return tokens(hlc.now());
    }

    List<CredentialCatalog.Token> tokens(Timestamp at) {
        byte[][] range = CredentialCatalog.tokens();
        serve(new CommitRequest.RangeRead(SystemObjects.CREDENTIAL, range[0], range[1]), at);
        try {
            return CredentialCatalog.allTokens(store, at);
        } catch (IOException e) {
            throw new EngineException("reading tokens at " + at, e);
        }
    }

    /**
     * The server's secret (A-19), made from {@code entropy} and committed the first time it is asked for, and the same
     * ever after. Two first asks at once: one commits, the other reads what it committed.
     */
    public byte[] serverSecret(dev.vexelray.knowledge.time.SecretEntropy entropy) {
        for (int attempt = 0; attempt < 3; attempt++) {
            Timestamp at = hlc.now();
            serve(new CommitRequest.KeyRead(SystemObjects.CREDENTIAL, CredentialCatalog.secretKey()), at);
            Optional<byte[]> found;
            try {
                found = CredentialCatalog.secret(store, at);
            } catch (IOException e) {
                throw new EngineException("reading the server's secret", e);
            }
            if (found.isPresent()) {
                return found.get();
            }
            byte[] fresh = entropy.bytes(32);
            Outcome o = decide(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false,
                    List.of(new CommitRecord.Write(SystemObjects.CREDENTIAL, CredentialCatalog.secretKey(),
                            CredentialCatalog.encodeSecret(fresh))),
                    List.of(new CommitRequest.KeyRead(SystemObjects.CREDENTIAL, CredentialCatalog.secretKey())),
                    List.of(), List.of()));
            if (o.committed()) {
                return fresh;
            }
        }
        throw new EngineException("could not make the server's secret: three commits conflicted");
    }

    /** The shard's clock now, in microseconds since the epoch: what a token's expiry is compared with. */
    public long nowMicros() {
        return hlc.now().wallMicros();
    }

    /** Roles, memberships, grants and policies now. */
    public SecurityCatalog.State security() {
        return security(hlc.now());
    }

    /**
     * The same as far as this replica has applied it, which any of them may tell and nobody is to rely on: the leader
     * may be further, and another leader's may be other.
     */
    public SecurityCatalog.State knownSecurity() {
        try {
            return security.at(Timestamp.MAX);
        } catch (IOException e) {
            throw new EngineException("reading roles and grants", e);
        }
    }

    /** The table's owner and whether its row security is on, now. */
    public Optional<Catalog.Table> catalogTable(String name) {
        return schema(hlc.now()).table(name);
    }

    static Catalog.Table table(Catalog.Schema schema, String name) {
        return schema.table(name).orElseThrow(() -> new EngineException("no table " + name));
    }

    /** What the sequencer decides on {@code c}, waited for. */
    private Outcome decide(CommitRequest c) {
        return await(leader().sequencer.submit(c));
    }

    Outcome await(java.util.concurrent.CompletableFuture<Outcome> outcome) {
        return waited(outcome);
    }

    private <T> T waited(java.util.concurrent.CompletableFuture<T> outcome) {
        try {
            return outcome.get(settings.waitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for a commit's outcome", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof NotLeader n) {
                throw n;
            }
            throw new EngineException("the commit failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new EngineException("no outcome in " + settings.waitMillis() + " ms; is the shard being driven?", e);
        }
    }

    void opened(Timestamp snapshot) {
        snapshots.merge(snapshot, 1, Integer::sum);
    }

    void closed(Timestamp snapshot) {
        snapshots.computeIfPresent(snapshot, (k, n) -> n == 1 ? null : n - 1);
    }

    /** Names a key for a conflict: a table and a row's ID where it is one. */
    String describe(int objectId, byte[] key) {
        try {
            Catalog.Schema s = catalog.at(Timestamp.MAX);
            Catalog.Table t = s.byId().get(objectId);
            if (t != null) {
                return t.def().name() + " " + Keys.decode(key).getLast();
            }
            for (Catalog.Table table : s.byName().values()) {
                if (table.idIndexId() == objectId) {
                    return "the ID index of " + table.def().name() + " " + Keys.decode(key);
                }
                int i = table.indexIds().indexOf(objectId);
                if (i >= 0) {
                    return "index " + table.def().allIndexes().get(i).name() + " " + Keys.decode(key);
                }
            }
        } catch (IOException | RuntimeException e) {
            // fall through to the raw form
        }
        return Sequencer.describeRaw(objectId, key);
    }

    @Override
    public void close() throws IOException {
        Leader l = leader;
        if (l != null) {
            // Its steps have ended, so nothing would answer whoever still waits for one.
            l.sequencer.stop("the shard was closed");
            follow("the shard was closed");
        }
        replica.close();
        store.close();
    }
}
