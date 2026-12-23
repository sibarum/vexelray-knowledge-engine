package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.txn.Access;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * One shard as an {@link Engine} (slice 1 plan §5): storage, indexes and transactions wired together. Either it opens
 * the shard and hands its steps to a {@link Driver}, and closes both; or it is built over a shard opened, driven and
 * closed by something else (slice R plan §6.3): on {@code vexelray-runtime}, the provider of the shard and its step
 * daemons.
 */
public final class ShardEngine implements Engine {

    private final Shard shard;
    /** The driver this engine started and closes, with the shard; null over a shard it does not own. */
    private final Driver driver;
    /** What closing this engine closes instead, over a shard something else owns; null if nothing. */
    private final AutoCloseable owner;
    private final dev.vexelray.knowledge.api.query.AuditSink audit;
    private final long maxRows;
    /** The role it acts as (M6): {@code $owner}, unless made by {@link #as(String)}. */
    private final String role;
    /** The privileges its session has used, so the audit records each one's first use (A-14). */
    private final java.util.Set<dev.vexelray.knowledge.api.security.Privilege> used =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private ShardEngine(Shard shard, Driver driver, AutoCloseable owner) {
        this(shard, driver, owner, Role.OWNER);
    }

    private ShardEngine(Shard shard, Driver driver, AutoCloseable owner, String role) {
        this.role = role;
        this.shard = shard;
        this.driver = driver;
        this.owner = owner;
        this.audit = shard.settings().audit();
        this.maxRows = shard.settings().maxRows();
    }

    /**
     * An engine over {@code shard}, which is open and whose steps something else calls. Closing this engine leaves
     * the shard open: its owner closes it.
     */
    public ShardEngine(Shard shard) {
        this(shard, null, null);
    }

    /**
     * An engine over {@code shard}, which is open and belongs to {@code owner}: closing this engine closes the owner,
     * which closes the shard. For handing an engine over a runtime's shard to code that closes what it opened, as the
     * suites do (slice R plan W3).
     */
    public ShardEngine(Shard shard, AutoCloseable owner) {
        this(shard, null, java.util.Objects.requireNonNull(owner, "owner"));
    }

    /** Opens, recovering, the shard in {@code dir}, and starts {@code driver} on its steps. */
    public static ShardEngine open(Path dir, ShardSettings settings, Driver driver) throws IOException {
        return open(new DirectoryFileIO(dir), settings, driver);
    }

    /**
     * Opens, recovering, the shard in {@code io}, telling {@code driver}'s {@link Driver#wakeup() wakeup} of the work
     * queued for its steps, and starts {@code driver} on them.
     */
    public static ShardEngine open(FileIO io, ShardSettings settings, Driver driver) throws IOException {
        Shard shard = Shard.open(io, settings, driver.wakeup());
        driver.start(shard.steps());
        return new ShardEngine(shard, driver, null);
    }

    /**
     * This engine as {@code role} (M6 plan §6.4): the same shard, with every transaction, query, schema change, feed and
     * change to roles and grants checked against what the role may do, and the catalog showing only what it may see
     * (A-20). What a session acts through once it has logged in, and how an application tests its own grants in
     * process. Closing it closes nothing.
     *
     * @throws EngineException if there is no such role now
     */
    public ShardEngine as(String role) {
        if (!role.equals(Role.OWNER)) {
            shard.access(role);
        }
        return new ShardEngine(shard, null, null, role);
    }

    /** The role it acts as. */
    public String role() {
        return role;
    }

    /** What its role may do now; {@code null} for {@code $owner}. */
    private Access access() {
        return role.equals(Role.OWNER) ? null : shard.access(role);
    }

    @Override
    public Outcome ddl(Ddl ddl) {
        return shard.ddl(ddl, role);
    }

    @Override
    public Outcome register(Schema schema) {
        return shard.register(schema, role);
    }

    @Override
    public Outcome register(dev.vexelray.knowledge.api.Definitions definitions) {
        return shard.register(definitions, role);
    }

    @Override
    public void use(Schema schema) {
        shard.use(schema);
    }

    @Override
    public Txn begin(TxnOptions options) {
        return begin(options, Planner.Chooser.CHEAPEST);
    }

    /**
     * Begins a transaction whose queries read each scan by the path {@code chooser} picks rather than the cheapest:
     * for tests that check every path gives the same rows (slice 2 plan §8.4).
     */
    public Txn begin(TxnOptions options, Planner.Chooser chooser) {
        QueryTxn t = new QueryTxn(shard.begin(options, role), chooser, audit, maxRows);
        if (options.trusted() || options.trustedSnapshot() != null) {
            used(dev.vexelray.knowledge.api.security.Privilege.TRUSTED_CLOCK);
        }
        return t;
    }

    /**
     * Records a use of {@code p} by this engine's session (A-14): its first, or each with
     * {@code knowledge.audit.privileges=all}. An engine made by {@link #as(String)} is one session's.
     */
    void used(dev.vexelray.knowledge.api.security.Privilege p) {
        if (used.add(p) || shard.audit().settings().everyUse()) {
            shard.audit().record(role, null, dev.vexelray.knowledge.api.security.SecurityEvent.PRIVILEGE, p.name());
        }
    }

    /** A transaction at {@code snapshot}, which the shard has applied, or now if {@code null}, as this engine's role: a micro-commit's. */
    Txn beginApplied(dev.vexelray.knowledge.api.Timestamp snapshot) {
        return shard.beginApplied(snapshot, role);
    }

    @Override
    public dev.vexelray.knowledge.api.CommitStream stream() {
        return new ShardCommitStream(this);
    }

    @Override
    public dev.vexelray.knowledge.api.Changefeed feed(dev.vexelray.knowledge.api.FeedOptions options) {
        return shard.feed(options, role);
    }

    /**
     * Roles, grants and policies, changed as this engine's role: {@code $owner} unless made by {@link #as(String)},
     * since the code holding the engine owns the store (M6, A-12).
     */
    @Override
    public dev.vexelray.knowledge.api.security.Security security() {
        return new ShardSecurity(shard, role, this::used);
    }

    @Override
    public dev.vexelray.knowledge.api.Replicas replicas() {
        return new dev.vexelray.knowledge.api.Replicas() {
            @Override
            public List<dev.vexelray.knowledge.api.ReplicaInfo> list() {
                admin("list the replicas");
                return replicas(shard.replication());
            }

            @Override
            public int handOver(int to) {
                admin("hand over the lead");
                return shard.handOver(to, role);
            }

            private void admin(String what) {
                new ShardSecurity(shard, role, ShardEngine.this::used).admin(what);
            }
        };
    }

    @Override
    public <T> T run(dev.vexelray.knowledge.api.RunOptions options, java.util.function.Function<Txn, T> work) {
        return dev.vexelray.knowledge.api.Attempts.run(this, options,
                () -> dev.vexelray.knowledge.auth.Crypto.secretEntropy().bytes(16), work);
    }

    /** The number {@code t}, one of a shard's engine's, has in {@code priorities()}, or -1 if it has none. */
    public static long priority(Txn t) {
        return t instanceof QueryTxn q ? q.priority() : Shard.priority(t);
    }

    @Override
    public Optional<Outcome> settle(byte[] key) {
        return shard.settled(key, role);
    }

    /** The replicas as the one that {@code r} is of knows them: if it does not lead, it knows only itself. */
    static List<dev.vexelray.knowledge.api.ReplicaInfo> replicas(dev.vexelray.knowledge.txn.Replication r) {
        List<dev.vexelray.knowledge.api.ReplicaInfo> all = new java.util.ArrayList<>();
        all.add(new dev.vexelray.knowledge.api.ReplicaInfo(r.self(), r.leads(), r.term(), r.last(), 0, 0, false));
        for (dev.vexelray.knowledge.txn.Replication.Follower f : r.followers()) {
            all.add(new dev.vexelray.knowledge.api.ReplicaInfo(f.id(), false, r.term(), f.position(),
                    Math.max(0, r.last() - f.position()), f.silent(), f.copying()));
        }
        all.sort(java.util.Comparator.comparingInt(dev.vexelray.knowledge.api.ReplicaInfo::number));
        return List.copyOf(all);
    }

    @Override
    public Optional<TableDef> table(String name) {
        Access a = access();
        return a == null ? shard.table(name) : a.visible().table(name).map(dev.vexelray.knowledge.txn.Catalog.Table::def);
    }

    @Override
    public Optional<GraphDef> graph(String name) {
        Access a = access();
        return a == null ? shard.graph(name) : a.visible().graph(name);
    }

    @Override
    public Optional<dev.vexelray.knowledge.api.EmbeddingDef> embedding(String key) {
        Access a = access();
        return a == null ? shard.embedding(key) : a.visible().embedding(key);
    }

    @Override
    public java.util.List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String space, int n) {
        return shard.take(space, n, role);
    }

    @Override
    public dev.vexelray.knowledge.api.vector.CoverageInfo coverage(String space) {
        return shard.coverage(space, role);
    }

    /** The shard beneath, for tests and diagnostics. */
    public Shard shard() {
        return shard;
    }

    /**
     * Stops the driver and closes the shard, if this engine opened them. Over a shard it does not own, closes the
     * shard's owner if it was given one, and otherwise does nothing. Commits acknowledged are durable; the next open
     * recovers them.
     */
    @Override
    public void close() {
        if (owner != null) {
            try {
                owner.close();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new EngineException("closing the shard's owner", e);
            }
            return;
        }
        if (driver == null) {
            return;
        }
        driver.close();
        try {
            shard.close();
        } catch (IOException e) {
            throw new EngineException("closing the shard", e);
        }
    }
}
