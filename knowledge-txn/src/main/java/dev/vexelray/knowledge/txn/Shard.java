package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.index.BTreeIndex;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.index.UniqueCheck;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.ClockOffsetException;
import dev.vexelray.knowledge.time.Hlc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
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
    final Registry registry = new Registry();
    private final Map<TableDef, List<NamedCheck>> compiledChecks = new ConcurrentHashMap<>();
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
                Catalog.Table t = created(id, def);
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, Catalog.tableKey(id), Catalog.encode(t)));
                writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                        Catalog.sequenceValue(id + objects(def))));
            }
            case Ddl.DropTable(String name) -> {
                Catalog.Table t = table(schema, name);
                for (Map.Entry<Catalog.Table, RefDef> e : schema.referencesTo(name)) {
                    if (e.getKey().id() != t.id()) {
                        throw new EngineException("table " + name + " is referenced by " + e.getKey().def().name()
                                + "." + e.getValue().column());
                    }
                }
                for (Catalog.Table x : schema.extensionsOf(name)) {
                    throw new EngineException("table " + name + " has extension " + x.def().name());
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.TABLE, t.catalogKey()));
            }
            case Ddl.AddColumn(String name, String column, ColumnType type) -> {
                Catalog.Table t = table(schema, name);
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(new Catalog.Table(t.id(), t.def().withColumn(column, type), t.indexIds(),
                                t.idIndexId()))));
            }
        }
        return await(sequencer.submit(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false, writes,
                List.of(), List.of(), List.of())));
    }

    private int nextId(Timestamp at) {
        int id;
        try {
            id = catalog.nextId(store, at);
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
    private static Catalog.Table created(int id, TableDef def) {
        List<Integer> indexIds = new ArrayList<>();
        for (int k = 1; k <= def.allIndexes().size(); k++) {
            indexIds.add(id + k);
        }
        return new Catalog.Table(id, def, indexIds, def.hierarchical() ? id + 1 + indexIds.size() : 0);
    }

    /** How many catalog ids a new table takes: its own, one per index, and its ID index if it is hierarchical. */
    private static int objects(TableDef def) {
        return 1 + def.allIndexes().size() + (def.hierarchical() ? 1 : 0);
    }

    /**
     * Registers entity types (slice 2 plan §7.3) in one schema transaction. New tables are created; a compatible change
     * to an existing one is applied, and a new index or check on it is built or checked over its rows at the
     * transaction's snapshot, in the same commit. That commit guards the table's whole row range, so a row written
     * after the snapshot refuses it and none is left out; writers whose snapshot is before it conflict on its
     * catalog row, as with any schema change. Slice 2's T7 replaces this with online builds.
     */
    public Outcome register(Schema schema) {
        List<EntityType<?>> types = List.copyOf(schema.types());
        List<ExtensionType<?, ?>> extensions = List.copyOf(schema.extensions());
        List<TableDef> defs = new ArrayList<>();
        types.forEach(x -> defs.add(x.table()));
        extensions.forEach(x -> defs.add(x.table()));
        Timestamp at = hlc.now();
        Catalog.Schema s = schema(at);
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
        if (!problems.isEmpty()) {
            throw new EngineException("cannot register: " + String.join("; ", problems));
        }
        List<CommitRecord.Write> writes = new ArrayList<>();
        List<CommitRequest.ReadItem> guards = new ArrayList<>();
        int first = changed.isEmpty() ? 0 : nextId(at);
        int next = first;
        for (TableDef def : changed.values()) {
            Optional<Catalog.Table> existing = s.table(def.name());
            Catalog.Table t;
            if (existing.isEmpty()) {
                t = created(next, def);
                next += objects(def);
            } else {
                Catalog.Table old = existing.get();
                List<Integer> ids = new ArrayList<>();
                for (IndexDef i : def.allIndexes()) {
                    int id = old.indexId(i.name());
                    ids.add(id >= 0 ? id : next++);
                }
                t = new Catalog.Table(old.id(), def, ids, old.idIndexId());
                Optional<String> violated = fill(old, t, at, writes);
                if (violated.isPresent()) {
                    return new Outcome.ConstraintViolated(violated.get());
                }
                guards.add(new CommitRequest.RangeRead(old.id(), new byte[0], null));
            }
            if (next > Id.MAX_CLASSIFIER) {
                throw new EngineException("no catalog ids left");
            }
            writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(), Catalog.encode(t)));
        }
        if (next != first) {
            writes.add(new CommitRecord.Write(SystemObjects.SEQUENCE, Catalog.SEQUENCE_ROW,
                    Catalog.sequenceValue(next)));
        }
        Outcome outcome = writes.isEmpty() ? new Outcome.Committed(at)
                : await(sequencer.submit(new CommitRequest(nextTxnId(), null, at, hlc.current(), false, false, writes,
                        guards, List.of(), List.of())));
        if (outcome.committed()) {
            registry.add(types, extensions);
        }
        return outcome;
    }

    /**
     * Builds the indexes {@code now} adds to {@code old} over its rows at {@code at}, into {@code writes}, and checks
     * those rows against the checks it adds.
     *
     * @return the constraint a row breaks, if one does
     */
    private Optional<String> fill(Catalog.Table old, Catalog.Table now, Timestamp at, List<CommitRecord.Write> writes) {
        List<String> oldIndexes = old.def().allIndexes().stream().map(IndexDef::name).toList();
        List<SecondaryIndex> added = indexes(now).stream().filter(i -> !oldIndexes.contains(i.def().name())).toList();
        List<String> oldChecks = old.def().checks().stream().map(CheckDef::name).toList();
        List<NamedCheck> checks = checks(now).stream().filter(k -> !oldChecks.contains(k.name())).toList();
        if (added.isEmpty() && checks.isEmpty()) {
            return Optional.empty();
        }
        List<Map.Entry<Id, Row>> rows = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(old.id(), new byte[0], null, at)) {
            while (c.next()) {
                rows.add(Map.entry((Id) Keys.decode(c.key()).getLast(),
                        RowCodec.decode(now.def().types(), c.value())));
            }
        } catch (IOException e) {
            throw new EngineException("scanning " + old.def().name(), e);
        }
        TableDef def = now.def();
        for (Map.Entry<Id, Row> r : rows) {
            for (NamedCheck k : checks) {
                if (k.check().violated((source, column) -> r.getValue().get(def.columnIndex(column)))) {
                    return Optional.of("check " + def.name() + "." + k.name() + " fails for " + r.getKey());
                }
            }
        }
        for (SecondaryIndex index : added) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (Map.Entry<Id, Row> r : rows) {
                Optional<UniqueCheck> u = index.uniqueCheck(r.getKey(), r.getValue());
                if (u.isPresent() && !seen.add(java.util.HexFormat.of().formatHex(u.get().prefix()))) {
                    return Optional.of(u.get().description() + " is not unique in the rows already stored");
                }
            }
            writes.addAll(index.rebuild(rows.iterator()));
        }
        return Optional.empty();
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

    /** The indexes of {@code table}, as the B-tree plugin makes them: registered here in code (slice 1 plan §7.6). */
    List<SecondaryIndex> indexes(Catalog.Table table) {
        List<SecondaryIndex> out = new ArrayList<>();
        List<IndexDef> all = table.def().allIndexes();
        for (int i = 0; i < all.size(); i++) {
            out.add(BTreeIndex.PLUGIN.create(table.indexIds().get(i), all.get(i), table.def(),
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
            Catalog.Schema s = catalog.at(store, Timestamp.MAX);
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
        store.close();
    }
}
