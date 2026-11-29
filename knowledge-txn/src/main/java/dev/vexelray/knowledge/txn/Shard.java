package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.index.BTreeIndex;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.ClockOffsetException;
import dev.vexelray.knowledge.time.Hlc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One shard's transactional core (slice 1 plan §7.4, §7.5): the version store, the sequencer, the catalog and the ID
 * generator, and the transactions over them. It owns no threads: {@link #steps()} are for a driver to call.
 * {@code ShardEngine} wraps it as an {@code Engine}.
 */
public final class Shard implements AutoCloseable {

    final VersionStore store;
    final Sequencer sequencer;
    final Catalog catalog = new Catalog();
    final IdGenerator generator;
    final Hlc hlc;
    final ShardSettings settings;
    private final AtomicLong txnIds;
    /** Open snapshots and how many transactions hold each: what holds back the GC horizon. */
    private final ConcurrentSkipListMap<Timestamp, Integer> snapshots = new ConcurrentSkipListMap<>();

    private Shard(VersionStore store, Sequencer sequencer, IdGenerator generator, Hlc hlc, ShardSettings settings) {
        this.store = store;
        this.sequencer = sequencer;
        this.generator = generator;
        this.hlc = hlc;
        this.settings = settings;
        this.txnIds = new AtomicLong(hlc.current().wallMicros() << 4);
    }

    /**
     * Opens the shard in {@code io}, recovering it.
     *
     * <p>A read served before the restart was at most {@code max_offset} ahead of physical time then (the HLC's
     * bound), so a shard that existed before waits until physical time passes {@code open time + max_offset} before it
     * serves anything, as CockroachDB does. Every timestamp it issues afterwards is above every read served before,
     * and its timestamp cache starts from there, without its clock running ahead of physical time. A new shard has
     * served nothing and does not wait. The clock also restarts above every commit timestamp the log still holds.
     */
    public static Shard open(FileIO io, ShardSettings settings) throws IOException {
        VersionStore store = VersionStore.open(io, settings.store());
        try {
            Timestamp floor = Timestamp.ZERO;
            for (CommitRecord c : store.recovered().commits()) {
                floor = Timestamp.max(floor, c.commitTs());
            }
            boolean existed = !store.recovered().records().isEmpty() || store.segmentCount() > 0;
            Timestamp lowWater = Timestamp.ZERO;
            if (existed) {
                lowWater = Timestamp.ofMicros(settings.clock().nowMicros() + settings.maxOffsetMicros());
                try {
                    settings.clock().waitUntil(lowWater.wallMicros() + 1);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted waiting out max_offset on restart", e);
                }
            }
            Hlc hlc = new Hlc(settings.clock(), settings.maxOffsetMicros(), Timestamp.max(floor, lowWater));
            Shard[] self = new Shard[1];
            Sequencer sequencer = Sequencer.open(store, SequencerClock.of(hlc), settings.sequencer(), lowWater,
                    (o, k) -> self[0] == null ? Sequencer.describeRaw(o, k) : self[0].describe(o, k));
            IdGenerator generator = IdGenerator.open(store, settings.clock(), settings.generatorId(), hlc.now(),
                    settings.waitMillis());
            sequencer.systemWriter(generator);
            self[0] = new Shard(store, sequencer, generator, hlc, settings);
            return self[0];
        } catch (IOException | RuntimeException e) {
            store.close();
            throw e;
        }
    }

    /** The sequencer, the flusher and the compactor, for a driver to call. */
    public List<Step> steps() {
        return List.of(
                new Step("sequencer", sequencer::step),
                new Step("flusher", store::flushStep),
                new Step("compactor", () -> store.compactStep(horizon())));
    }

    /** The GC horizon: min(oldest open snapshot, now − R). Nothing at or above it is collected. */
    public Timestamp horizon() {
        Timestamp retained = hlc.current().plusMicros(-settings.retentionMicros());
        Map.Entry<Timestamp, Integer> oldest = snapshots.firstEntry();
        return oldest == null ? retained : Timestamp.min(oldest.getKey(), retained);
    }

    /** Begins a transaction (slice 1 plan §7.5). */
    public Txn begin(TxnOptions options) {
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
        return new Transaction(this, options, snapshot);
    }

    /** Applies a schema change in a transaction of its own. */
    public Outcome ddl(Ddl ddl) {
        Timestamp at = hlc.now();
        Catalog.Schema schema = schema(at);
        List<CommitRecord.Write> writes = new ArrayList<>();
        switch (ddl) {
            case Ddl.CreateTable(TableDef def) -> {
                if (schema.table(def.name()).isPresent()) {
                    throw new EngineException("table " + def.name() + " exists");
                }
                for (IndexDef i : def.indexes()) {
                    if (schema.index(i.name()).isPresent()) {
                        throw new EngineException("an index named " + i.name() + " exists");
                    }
                }
                int id;
                try {
                    id = catalog.nextId(store, at);
                } catch (IOException e) {
                    throw new EngineException("reading $sequence", e);
                }
                if (id > Id.MAX_CLASSIFIER) {
                    throw new EngineException("no catalog ids left");
                }
                // The table takes the next id, its indexes the ones after: a table's id is its rows' classifier,
                // an index's is only its object id in the store.
                List<Integer> indexIds = new ArrayList<>();
                for (int k = 1; k <= def.indexes().size(); k++) {
                    indexIds.add(id + k);
                }
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, Catalog.tableKey(id),
                        Catalog.encode(new Catalog.Table(id, def, indexIds))));
                writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                        Catalog.sequenceValue(id + 1 + indexIds.size())));
            }
            case Ddl.DropTable(String name) -> writes.add(CommitRecord.Write.delete(SystemObjects.TABLE,
                    table(schema, name).catalogKey()));
            case Ddl.AddColumn(String name, String column, ColumnType type) -> {
                Catalog.Table t = table(schema, name);
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(new Catalog.Table(t.id(), t.def().withColumn(column, type), t.indexIds()))));
            }
        }
        return await(sequencer.submit(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false, writes,
                List.of(), List.of(), List.of())));
    }

    /** The indexes of {@code table}, as the B-tree plugin makes them: registered here in code (slice 1 plan §7.6). */
    List<SecondaryIndex> indexes(Catalog.Table table) {
        List<SecondaryIndex> out = new ArrayList<>();
        for (int i = 0; i < table.def().indexes().size(); i++) {
            out.add(BTreeIndex.PLUGIN.create(table.indexIds().get(i), table.def().indexes().get(i), table.def(),
                    sequencer::appliedWatermark));
        }
        return out;
    }

    /** The table's definition now. */
    public Optional<TableDef> table(String name) {
        return schema(hlc.now()).table(name).map(Catalog.Table::def);
    }

    // ---- for transactions ----

    long nextTxnId() {
        return txnIds.incrementAndGet();
    }

    /** Waits until a read at {@code at} may be served, then records it in the timestamp cache. */
    void serve(CommitRequest.ReadItem item, Timestamp at) {
        try {
            sequencer.serve(item, at, settings.waitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting to read at " + at, e);
        } catch (TimeoutException | ClockOffsetException e) {
            throw new EngineException("cannot read at " + at + ": " + e.getMessage(), e);
        }
    }

    /** The schema at {@code at}, waiting for the watermark. */
    Catalog.Schema schema(Timestamp at) {
        serve(new CommitRequest.RangeRead(SystemObjects.TABLE, new byte[0], null), at);
        try {
            return catalog.at(store, at);
        } catch (IOException e) {
            throw new EngineException("reading the catalog at " + at, e);
        }
    }

    static Catalog.Table table(Catalog.Schema schema, String name) {
        return schema.table(name).orElseThrow(() -> new EngineException("no table " + name));
    }

    Outcome await(java.util.concurrent.CompletableFuture<Outcome> outcome) {
        try {
            return outcome.get(settings.waitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for a commit's outcome", e);
        } catch (ExecutionException e) {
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
            Catalog.Table t = catalog.at(store, Timestamp.MAX).byId().get(objectId);
            if (t != null) {
                return t.def().name() + " " + Keys.decode(key).getFirst();
            }
        } catch (IOException | RuntimeException e) {
            // fall through to the raw form
        }
        return Sequencer.describeRaw(objectId, key);
    }

    @Override
    public void close() throws IOException {
        store.close();
    }
}
