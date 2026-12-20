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
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.io.IOException;
import java.nio.file.Path;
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

    private ShardEngine(Shard shard, Driver driver, AutoCloseable owner) {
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

    @Override
    public Outcome ddl(Ddl ddl) {
        return shard.ddl(ddl);
    }

    @Override
    public Outcome register(Schema schema) {
        return shard.register(schema);
    }

    @Override
    public Outcome register(dev.vexelray.knowledge.api.Definitions definitions) {
        return shard.register(definitions);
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
        return new QueryTxn(shard.begin(options), chooser, audit, maxRows);
    }

    @Override
    public dev.vexelray.knowledge.api.CommitStream stream() {
        return new ShardCommitStream(this);
    }

    @Override
    public dev.vexelray.knowledge.api.Changefeed feed(dev.vexelray.knowledge.api.FeedOptions options) {
        return shard.feed(options);
    }

    /** Roles, grants and policies, changed as {@code $owner}: the code holding this engine owns the store (M6, A-12). */
    @Override
    public dev.vexelray.knowledge.api.security.Security security() {
        return new ShardSecurity(shard, dev.vexelray.knowledge.api.security.Role.OWNER);
    }

    @Override
    public Optional<TableDef> table(String name) {
        return shard.table(name);
    }

    @Override
    public Optional<GraphDef> graph(String name) {
        return shard.graph(name);
    }

    @Override
    public Optional<dev.vexelray.knowledge.api.EmbeddingDef> embedding(String key) {
        return shard.embedding(key);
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
