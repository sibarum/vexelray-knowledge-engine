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
 * One shard as an {@link Engine} (slice 1 plan §5): storage, indexes and transactions wired together, its steps handed
 * to a {@link Driver}. What a shard-replica runtime's daemons will host later.
 */
public final class ShardEngine implements Engine {

    private final Shard shard;
    private final Driver driver;
    private final dev.vexelray.knowledge.api.query.AuditSink audit;
    private final long maxRows;

    private ShardEngine(Shard shard, Driver driver, dev.vexelray.knowledge.api.query.AuditSink audit, long maxRows) {
        this.audit = audit;
        this.maxRows = maxRows;
        this.shard = shard;
        this.driver = driver;
    }

    /** Opens, recovering, the shard in {@code dir}, and starts {@code driver} on its steps. */
    public static ShardEngine open(Path dir, ShardSettings settings, Driver driver) throws IOException {
        return open(new DirectoryFileIO(dir), settings, driver);
    }

    /** Opens, recovering, the shard in {@code io}, and starts {@code driver} on its steps. */
    public static ShardEngine open(FileIO io, ShardSettings settings, Driver driver) throws IOException {
        Shard shard = Shard.open(io, settings);
        driver.start(shard.steps());
        return new ShardEngine(shard, driver, settings.audit(), settings.maxRows());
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

    /** Stops the driver and closes the shard. Commits acknowledged are durable; the next open recovers them. */
    @Override
    public void close() {
        driver.close();
        try {
            shard.close();
        } catch (IOException e) {
            throw new EngineException("closing the shard", e);
        }
    }
}
