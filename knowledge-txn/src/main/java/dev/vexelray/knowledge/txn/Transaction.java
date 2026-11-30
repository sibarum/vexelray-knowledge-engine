package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Isolation;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.index.UniqueCheck;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction (slice 1 plan §7.5). Reads wait for the applied watermark to reach their snapshot, are recorded in the
 * timestamp cache and the read set, and see the transaction's own writes. Writes are buffered, last write to a row
 * wins, and handed to the sequencer at commit with the catalog rows of the tables written as guards, so a concurrent
 * schema change to one refuses the commit. {@code NOT NULL} and types are checked at write time.
 *
 * <p><b>Indexes</b> (§7.6) are maintained here: a row write also writes the index entries it changes, computed from
 * the row as it was at the snapshot (or as this transaction last wrote it). If the row changed after the snapshot the
 * row write conflicts, so the entries are right for every commit that is accepted. Unique indexes are checked by the
 * sequencer, against the latest state.
 *
 * <p><b>References</b> (slice 2 plan §7.4). A reference's classifier is checked at write time. Deleting a row applies
 * the {@code CASCADE} and {@code SET_NULL} rules of the references to it at once, through their reverse indexes. The
 * rest waits for commit, when the transaction's writes are final, so entities may be written in any order: every
 * reference in a row it writes must name a row that exists in its own view, and that row's key becomes a <em>key
 * guard</em>; every row it deletes must have no referrer left in its view, and the reverse-index range of each
 * reference to its table becomes a <em>range guard</em>. The sequencer refuses the commit if anything was written
 * under a guard after the snapshot. This is the well-formedness {@code proofs/KnowledgeProofs/References.lean}
 * assumes of each commit, from which no committed state has a dangling reference. Check constraints are evaluated
 * at commit on the final rows too.
 */
final class Transaction implements Txn {

    private static final List<ColumnType> ID = List.of(ColumnType.ID);

    /** A row this transaction has written, as it now stands. */
    private record Written(Catalog.Table table, Id id, Row row) {
    }

    private final Shard shard;
    private final TxnOptions options;
    private final Timestamp begun;
    private Timestamp statement;
    private Timestamp firstWrite;
    private Catalog.Schema schema;
    private Timestamp schemaAt;
    private final Map<CommitRequest.ObjectKey, CommitRecord.Write> writes = new LinkedHashMap<>();
    private final Map<CommitRequest.ObjectKey, Written> rows = new LinkedHashMap<>();
    private final Map<Integer, byte[]> guards = new LinkedHashMap<>();
    private final List<CommitRequest.ReadItem> reads = new ArrayList<>();
    private boolean finished;
    private boolean firstStatement = true;

    Transaction(Shard shard, TxnOptions options, Timestamp snapshot) {
        this.shard = shard;
        this.options = options;
        this.begun = snapshot;
        this.statement = snapshot;
        shard.opened(snapshot);
    }

    @Override
    public Timestamp snapshot() {
        return statement;
    }

    /** The snapshot a statement reads at: the transaction's, or under READ COMMITTED a fresh one. */
    private Timestamp statement() {
        open();
        if (options.isolation() == Isolation.READ_COMMITTED && !firstStatement) {
            statement = shard.hlc.now();
        }
        firstStatement = false;
        return statement;
    }

    private Catalog.Schema schema(Timestamp at) {
        if (schema == null || !at.equals(schemaAt)) {
            schema = shard.schema(at);
            schemaAt = at;
        }
        return schema;
    }

    private Catalog.Table table(String name, Timestamp at) {
        return Shard.table(schema(at), name);
    }

    /** The table whose rows have {@code id}'s classifier. */
    private Catalog.Table tableOf(Id id, Timestamp at) {
        Catalog.Table t = schema(at).byId().get(id.classifier());
        if (t == null) {
            throw new EngineException("no table has classifier " + id.classifier() + ", as " + id + " does");
        }
        return t;
    }

    // ---- writes ----

    @Override
    public Id insert(String table, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row, at);
        Id id = shard.generator.next(t.id());
        write(t, id, null, row, at);                    // a fresh ID: there is no row before it
        return id;
    }

    @Override
    public void update(String table, Id id, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row, at);
        write(t, id, current(t, id, at), row, at);
    }

    @Override
    public void delete(String table, Id id) {
        Timestamp at = statement();
        deleteRow(table(table, at), id, at);
    }

    /** Checks a row's types, {@code NOT NULL} and its references' classifiers. */
    private void check(Catalog.Table t, Row row, Timestamp at) {
        try {
            t.def().check(row);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
        for (RefDef r : t.def().references()) {
            if (row.get(t.def().columnIndex(r.column())) instanceof Id v) {
                Catalog.Table target = table(r.target(), at);
                if (v.classifier() != target.id()) {
                    throw new EngineException(t.def().name() + "." + r.column() + " references " + r.target()
                            + ", whose classifier is " + target.id() + ", but " + v + " has classifier "
                            + v.classifier());
                }
            }
        }
    }

    /** Writes row {@code id} of {@code t} from {@code before} to {@code after} ({@code null} for none), with its index entries. */
    private void write(Catalog.Table t, Id id, Row before, Row after, Timestamp at) {
        byte[] key = key(id);
        buffer(new CommitRecord.Write(t.id(), key, after == null ? null : RowCodec.encode(t.def().types(), after)));
        for (SecondaryIndex index : shard.indexes(t)) {
            for (CommitRecord.Write w : index.changes(id, before, after)) {
                buffer(w);
            }
        }
        rows.put(new CommitRequest.ObjectKey(t.id(), key), new Written(t, id, after));
        guards.putIfAbsent(t.id(), t.catalogKey());
        if (firstWrite == null) {
            firstWrite = at;
        }
    }

    /**
     * Deletes row {@code id} of {@code t} and applies the {@code CASCADE} and {@code SET_NULL} rules of the references
     * to it, recursively. {@code RESTRICT} is checked at commit, against the final writes.
     */
    private void deleteRow(Catalog.Table t, Id id, Timestamp at) {
        Row before = current(t, id, at);
        write(t, id, before, null, at);
        if (before == null) {
            return;                                     // nothing was there, so nothing refers to it
        }
        for (Map.Entry<Catalog.Table, RefDef> e : schema(at).referencesTo(t.def().name())) {
            Catalog.Table referrer = e.getKey();
            RefDef r = e.getValue();
            if (r.onDelete() == DeleteRule.RESTRICT) {
                continue;
            }
            for (Id rid : referrers(referrer, r, id, at)) {
                if (r.onDelete() == DeleteRule.CASCADE) {
                    deleteRow(referrer, rid, at);
                } else {
                    Row row = current(referrer, rid, at);
                    if (row != null) {
                        List<Object> values = new ArrayList<>(row.size());
                        for (int i = 0; i < row.size(); i++) {
                            values.add(row.get(i));
                        }
                        values.set(referrer.def().columnIndex(r.column()), null);
                        write(referrer, rid, row, Row.of(values), at);
                    }
                }
            }
        }
    }

    /** The IDs of the rows of {@code referrer} whose reference {@code r} names {@code id}, in this transaction's view. */
    private List<Id> referrers(Catalog.Table referrer, RefDef r, Id id, Timestamp at) {
        SecondaryIndex idx = reverseIndex(referrer, r);
        SecondaryIndex.Bounds b = idx.bounds(KeyRange.equal(id));
        List<Id> out = new ArrayList<>();
        for (byte[] entry : range(idx.objectId(), b.from(), b.to(), at).keySet()) {
            out.add(idx.id(entry));
        }
        return out;
    }

    private SecondaryIndex reverseIndex(Catalog.Table referrer, RefDef r) {
        String name = referrer.def().reverseIndex(r).name();
        for (SecondaryIndex idx : shard.indexes(referrer)) {
            if (idx.def().name().equals(name)) {
                return idx;
            }
        }
        throw new IllegalStateException("no reverse index " + name);
    }

    private void buffer(CommitRecord.Write w) {
        writes.put(new CommitRequest.ObjectKey(w.objectId(), w.key()), w);
    }

    // ---- entities ----

    @Override
    public <T> Ref<T> newRef(EntityType<T> type) {
        Timestamp at = statement();
        shard.registry.require(type);
        return Ref.of(shard.generator.next(table(type.table().name(), at).id()));
    }

    @Override
    public <T> void put(T entity) {
        if (entity == null) {
            throw new EngineException("put(null)");
        }
        Timestamp at = statement();
        EntityType<T> type = shard.registry.typeOf(entity);
        Catalog.Table t = table(type.table().name(), at);
        Ref<T> ref = type.id(entity);
        if (ref == null) {
            throw new EngineException(type.javaType().getSimpleName() + " has a null @Id");
        }
        Id id = ref.id();
        if (id.classifier() != t.id()) {
            throw new EngineException(id + " has classifier " + id.classifier() + ", not " + t.def().name() + "'s "
                    + t.id());
        }
        Row row;
        try {
            row = shard.registry.mapping(t, type).toStored(type.toRow(entity));
        } catch (IllegalArgumentException e) {
            throw new EngineException(type.javaType().getSimpleName() + ": " + e.getMessage(), e);
        }
        check(t, row, at);
        write(t, id, current(t, id, at), row, at);
    }

    @Override
    public <T> Optional<T> get(Ref<T> ref) {
        Timestamp at = statement();
        Catalog.Table t = tableOf(ref.id(), at);
        EntityType<T> type = shard.registry.typeOf(t);
        Row row = current(t, ref.id(), at);
        return row == null ? Optional.empty()
                : Optional.of(type.fromRow(ref.id(), shard.registry.mapping(t, type).fromStored(row)));
    }

    @Override
    public void delete(Ref<?> ref) {
        Timestamp at = statement();
        deleteRow(tableOf(ref.id(), at), ref.id(), at);
    }

    // ---- reads ----

    /** Row {@code id} of {@code t} as this transaction sees it at {@code at}; {@code null} if none. */
    private Row current(Catalog.Table t, Id id, Timestamp at) {
        byte[] key = key(id);
        CommitRecord.Write own = writes.get(new CommitRequest.ObjectKey(t.id(), key));
        if (own != null) {
            return own.isTombstone() ? null : decode(t, own.value());
        }
        CommitRequest.KeyRead read = new CommitRequest.KeyRead(t.id(), key);
        shard.serve(read, at);
        reads.add(read);
        try {
            byte[] value = shard.store.get(t.id(), key, at);
            return value == null ? null : decode(t, value);
        } catch (IOException e) {
            throw new EngineException("reading " + t.def().name() + " " + id, e);
        }
    }

    @Override
    public Optional<Row> get(String table, Id id) {
        Timestamp at = statement();
        return Optional.ofNullable(current(table(table, at), id, at));
    }

    @Override
    public RowCursor scan(String table) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        TreeMap<byte[], byte[]> found = range(t.id(), new byte[0], null, at);
        List<Map.Entry<Id, Row>> out = new ArrayList<>();
        for (Map.Entry<byte[], byte[]> e : found.entrySet()) {
            out.add(Map.entry((Id) Keys.decode(e.getKey()).getFirst(), decode(t, e.getValue())));
        }
        return cursor(out.iterator());
    }

    @Override
    public RowCursor scanIndex(String index, KeyRange range) {
        Timestamp at = statement();
        Map.Entry<Catalog.Table, Integer> where = schema(at).index(index)
                .orElseThrow(() -> new EngineException("no index " + index));
        Catalog.Table t = where.getKey();
        SecondaryIndex idx = shard.indexes(t).get(where.getValue());
        SecondaryIndex.Bounds bounds;
        try {
            bounds = idx.bounds(range);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
        List<Map.Entry<Id, Row>> out = new ArrayList<>();
        for (byte[] entry : range(idx.objectId(), bounds.from(), bounds.to(), at).keySet()) {
            Id id = idx.id(entry);
            Row row = current(t, id, at);
            if (row == null) {
                throw new EngineException("index " + index + " names " + id + ", which " + t.def().name()
                        + " does not hold at " + at);
            }
            out.add(Map.entry(id, row));
        }
        return cursor(out.iterator());
    }

    /** The live keys of {@code objectId} in {@code [from, to)} at {@code at} with their values, own writes applied. */
    private TreeMap<byte[], byte[]> range(int objectId, byte[] from, byte[] to, Timestamp at) {
        CommitRequest.RangeRead read = new CommitRequest.RangeRead(objectId, from, to);
        shard.serve(read, at);
        reads.add(read);
        TreeMap<byte[], byte[]> found = new TreeMap<>(Arrays::compareUnsigned);
        try (VersionStore.Cursor c = shard.store.scan(objectId, from, to, at)) {
            while (c.next()) {
                found.put(c.key(), c.value());
            }
        } catch (IOException e) {
            throw new EngineException("scanning object " + objectId, e);
        }
        for (CommitRecord.Write w : writes.values()) {
            if (read.covers(w.objectId(), w.key())) {
                if (w.isTombstone()) {
                    found.remove(w.key());
                } else {
                    found.put(w.key(), w.value());
                }
            }
        }
        return found;
    }

    private static RowCursor cursor(Iterator<Map.Entry<Id, Row>> it) {
        return new RowCursor() {
            Map.Entry<Id, Row> current;

            @Override
            public boolean next() {
                current = it.hasNext() ? it.next() : null;
                return current != null;
            }

            @Override
            public Id id() {
                return entry().getKey();
            }

            @Override
            public Row row() {
                return entry().getValue();
            }

            private Map.Entry<Id, Row> entry() {
                if (current == null) {
                    throw new NoSuchElementException();
                }
                return current;
            }

            @Override
            public void close() {
            }
        };
    }

    // ---- commit ----

    @Override
    public Outcome commit(CommitOptions options) {
        return shard.await(commitAsync(options));
    }

    @Override
    public CompletableFuture<Outcome> commitAsync(CommitOptions commit) {
        open();
        finished = true;
        if (writes.isEmpty()) {
            shard.closed(begun);
            return CompletableFuture.completedFuture(new Outcome.Committed(statement));
        }
        Timestamp stamp = shard.hlc.current();
        if (commit.stamp() != null) {
            if (!options.trusted()) {
                shard.closed(begun);
                throw new EngineException("only a trusted client proposes a commit timestamp");
            }
            if (!shard.hlc.withinOffset(commit.stamp())) {
                shard.closed(begun);
                throw new EngineException("a commit stamp of " + commit.stamp() + " is more than max_offset ahead");
            }
            stamp = commit.stamp();
        }
        Map<CommitRequest.ObjectKey, CommitRequest.ReadItem> guardItems = new LinkedHashMap<>();
        for (Map.Entry<Integer, byte[]> g : guards.entrySet()) {
            guardItems.put(new CommitRequest.ObjectKey(SystemObjects.TABLE, g.getValue()),
                    new CommitRequest.KeyRead(SystemObjects.TABLE, g.getValue()));
        }
        String violated;
        try {
            violated = constraints(guardItems);
        } catch (RuntimeException e) {
            shard.closed(begun);
            throw e;
        }
        if (violated != null) {
            shard.closed(begun);
            return CompletableFuture.completedFuture(new Outcome.ConstraintViolated(violated));
        }
        Timestamp snapshot = options.isolation() == Isolation.READ_COMMITTED ? firstWrite : begun;
        List<UniqueCheck> unique = new ArrayList<>();
        for (Written w : rows.values()) {
            if (w.row() != null) {
                for (SecondaryIndex index : shard.indexes(w.table())) {
                    index.uniqueCheck(w.id(), w.row()).ifPresent(unique::add);
                }
            }
        }
        CommitRequest request = new CommitRequest(shard.nextTxnId(), commit.idempotencyKey(), snapshot, stamp,
                options.trusted(), options.priority(), List.copyOf(writes.values()), List.copyOf(guardItems.values()),
                reads, unique);
        return shard.sequencer.submit(request).whenComplete((o, e) -> shard.closed(begun));
    }

    /**
     * Checks the final writes against the checks and references of their tables, adding the guards references need
     * (slice 2 plan §7.4, §7.5).
     *
     * @return the first constraint violated, described; {@code null} if none
     */
    private String constraints(Map<CommitRequest.ObjectKey, CommitRequest.ReadItem> guardItems) {
        Timestamp at = statement;
        Catalog.Schema s = schema(at);
        String violated = null;
        for (Written w : List.copyOf(rows.values())) {
            Catalog.Table t = w.table();
            String name = t.def().name();
            if (w.row() != null) {
                for (Shard.NamedCheck k : shard.checks(t)) {
                    if (violated == null && k.check().violated((source, column) ->
                            w.row().get(t.def().columnIndex(column)))) {
                        violated = "check " + name + "." + k.name() + " fails for " + w.id();
                    }
                }
                for (RefDef r : t.def().references()) {
                    if (!(w.row().get(t.def().columnIndex(r.column())) instanceof Id v)) {
                        continue;
                    }
                    Catalog.Table target = s.table(r.target()).orElse(null);
                    if (target == null) {
                        violated = violated != null ? violated : name + "." + r.column() + " references " + r.target()
                                + ", which does not exist";
                        continue;
                    }
                    byte[] key = key(v);
                    if (violated == null && current(target, v, at) == null) {
                        violated = "reference " + name + "." + r.column() + " of " + w.id() + " names " + r.target()
                                + " " + v + ", which does not exist";
                    }
                    guardItems.putIfAbsent(new CommitRequest.ObjectKey(target.id(), key),
                            new CommitRequest.KeyRead(target.id(), key));
                }
            } else {
                for (Map.Entry<Catalog.Table, RefDef> e : s.referencesTo(name)) {
                    Catalog.Table referrer = e.getKey();
                    RefDef r = e.getValue();
                    SecondaryIndex idx = reverseIndex(referrer, r);
                    SecondaryIndex.Bounds b = idx.bounds(KeyRange.equal(w.id()));
                    TreeMap<byte[], byte[]> left = range(idx.objectId(), b.from(), b.to(), at);
                    if (violated == null && !left.isEmpty()) {
                        violated = "delete of " + name + " " + w.id() + " is restricted: "
                                + referrer.def().name() + "." + r.column() + " of " + idx.id(left.firstKey())
                                + " refers to it";
                    }
                    guardItems.putIfAbsent(new CommitRequest.ObjectKey(idx.objectId(), b.from()),
                            new CommitRequest.RangeRead(idx.objectId(), b.from(), b.to()));
                }
            }
        }
        return violated;
    }

    @Override
    public void close() {
        if (!finished) {
            finished = true;
            shard.closed(begun);
        }
    }

    private void open() {
        if (finished) {
            throw new EngineException("the transaction has committed or closed");
        }
    }

    private static byte[] key(Id id) {
        try {
            return Keys.encode(ID, List.of(id));
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
    }

    private static Row decode(Catalog.Table t, byte[] value) {
        try {
            return RowCodec.decode(t.def().types(), value);
        } catch (MalformedException e) {
            throw new EngineException("a row of " + t.def().name() + " is damaged: " + e.getMessage(), e);
        }
    }
}
