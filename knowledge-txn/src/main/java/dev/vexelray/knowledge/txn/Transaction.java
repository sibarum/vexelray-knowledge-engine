package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Isolation;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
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

    // ---- writes ----

    @Override
    public Id insert(String table, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row);
        Id id = shard.generator.next(t.id());
        write(t, id, null, row, at);                    // a fresh ID: there is no row before it
        return id;
    }

    @Override
    public void update(String table, Id id, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row);
        write(t, id, current(t, id, at), row, at);
    }

    @Override
    public void delete(String table, Id id) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        write(t, id, current(t, id, at), null, at);
    }

    private static void check(Catalog.Table t, Row row) {
        try {
            t.def().check(row);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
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

    private void buffer(CommitRecord.Write w) {
        writes.put(new CommitRequest.ObjectKey(w.objectId(), w.key()), w);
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
            byte[] k = w.key();
            if (w.objectId() == objectId && Arrays.compareUnsigned(k, from) >= 0
                    && (to == null || Arrays.compareUnsigned(k, to) < 0)) {
                if (w.isTombstone()) {
                    found.remove(k);
                } else {
                    found.put(k, w.value());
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
        Timestamp snapshot = options.isolation() == Isolation.READ_COMMITTED ? firstWrite : begun;
        List<CommitRequest.ObjectKey> guardKeys = new ArrayList<>();
        for (byte[] g : guards.values()) {
            guardKeys.add(new CommitRequest.ObjectKey(SystemObjects.TABLE, g));
        }
        List<UniqueCheck> unique = new ArrayList<>();
        for (Written w : rows.values()) {
            if (w.row() != null) {
                for (SecondaryIndex index : shard.indexes(w.table())) {
                    index.uniqueCheck(w.id(), w.row()).ifPresent(unique::add);
                }
            }
        }
        CommitRequest request = new CommitRequest(shard.nextTxnId(), commit.idempotencyKey(), snapshot, stamp,
                options.trusted(), options.priority(), List.copyOf(writes.values()), guardKeys, reads, unique);
        return shard.sequencer.submit(request).whenComplete((o, e) -> shard.closed(begun));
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
