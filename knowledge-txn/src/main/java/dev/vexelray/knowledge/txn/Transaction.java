package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Isolation;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction (slice 1 plan §7.5). Reads wait for the applied watermark to reach their snapshot, are recorded in the
 * timestamp cache and the read set, and see the transaction's own writes. Writes are buffered, last write to a row
 * wins, and handed to the sequencer at commit with the catalog rows of the tables written as guards, so a concurrent
 * schema change to one refuses the commit. {@code NOT NULL} and types are checked at write time.
 */
final class Transaction implements Txn {

    private static final List<ColumnType> ID = List.of(ColumnType.ID);

    private final Shard shard;
    private final TxnOptions options;
    private final Timestamp begun;
    private Timestamp statement;
    private Timestamp firstWrite;
    private Catalog.Schema schema;
    private Timestamp schemaAt;
    private final Map<CommitRequest.ObjectKey, CommitRecord.Write> writes = new LinkedHashMap<>();
    private final Set<Integer> written = new LinkedHashSet<>();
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

    private Catalog.Table table(String name, Timestamp at) {
        if (schema == null || !at.equals(schemaAt)) {
            schema = shard.schema(at);
            schemaAt = at;
        }
        return Shard.table(schema, name);
    }

    @Override
    public Id insert(String table, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row);
        Id id = shard.generator.next(t.id());
        put(t, id, row, at);
        return id;
    }

    @Override
    public void update(String table, Id id, Row row) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        check(t, row);
        put(t, id, row, at);
    }

    @Override
    public void delete(String table, Id id) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        write(t, new CommitRecord.Write(t.id(), key(id), null), at);
    }

    private static void check(Catalog.Table t, Row row) {
        try {
            t.def().check(row);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
    }

    private void put(Catalog.Table t, Id id, Row row, Timestamp at) {
        write(t, new CommitRecord.Write(t.id(), key(id), RowCodec.encode(t.def().types(), row)), at);
    }

    private void write(Catalog.Table t, CommitRecord.Write w, Timestamp at) {
        writes.put(new CommitRequest.ObjectKey(w.objectId(), w.key()), w);
        written.add(t.id());
        guards.putIfAbsent(t.id(), t.catalogKey());
        if (firstWrite == null) {
            firstWrite = at;
        }
    }

    @Override
    public Optional<Row> get(String table, Id id) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        byte[] key = key(id);
        CommitRecord.Write own = writes.get(new CommitRequest.ObjectKey(t.id(), key));
        if (own != null) {
            return own.isTombstone() ? Optional.empty() : Optional.of(decode(t, own.value()));
        }
        CommitRequest.KeyRead read = new CommitRequest.KeyRead(t.id(), key);
        shard.serve(read, at);
        reads.add(read);
        try {
            byte[] value = shard.store.get(t.id(), key, at);
            return value == null ? Optional.empty() : Optional.of(decode(t, value));
        } catch (IOException e) {
            throw new EngineException("reading " + table + " " + id, e);
        }
    }

    @Override
    public RowCursor scan(String table) {
        Timestamp at = statement();
        Catalog.Table t = table(table, at);
        CommitRequest.RangeRead read = new CommitRequest.RangeRead(t.id(), new byte[0], null);
        shard.serve(read, at);
        reads.add(read);
        TreeMap<byte[], byte[]> rows = new TreeMap<>(Arrays::compareUnsigned);
        try (VersionStore.Cursor c = shard.store.scan(t.id(), new byte[0], null, at)) {
            while (c.next()) {
                rows.put(c.key(), c.value());
            }
        } catch (IOException e) {
            throw new EngineException("scanning " + table, e);
        }
        for (CommitRecord.Write w : writes.values()) {
            if (w.objectId() == t.id()) {
                if (w.isTombstone()) {
                    rows.remove(w.key());
                } else {
                    rows.put(w.key(), w.value());
                }
            }
        }
        Iterator<Map.Entry<byte[], byte[]>> it = rows.entrySet().iterator();
        return new RowCursor() {
            Map.Entry<byte[], byte[]> current;

            @Override
            public boolean next() {
                current = it.hasNext() ? it.next() : null;
                return current != null;
            }

            @Override
            public Id id() {
                return (Id) Keys.decode(entry().getKey()).getFirst();
            }

            @Override
            public Row row() {
                return decode(t, entry().getValue());
            }

            private Map.Entry<byte[], byte[]> entry() {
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
        for (Map.Entry<Integer, byte[]> g : guards.entrySet()) {
            guardKeys.add(new CommitRequest.ObjectKey(SystemObjects.TABLE, g.getValue()));
        }
        CommitRequest request = new CommitRequest(shard.nextTxnId(), commit.idempotencyKey(), snapshot, stamp,
                options.trusted(), options.priority(), List.copyOf(writes.values()), guardKeys, reads);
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
