package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Extension;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.query.Result;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.Get;
import dev.vexelray.knowledge.wire.Got;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Planned;
import dev.vexelray.knowledge.wire.Reparent;
import dev.vexelray.knowledge.wire.Scan;
import dev.vexelray.knowledge.wire.ScanIndex;
import dev.vexelray.knowledge.wire.ScanUnder;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.SpaceAt;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction over the link (slice 5 plan §6.3): the server holds it, in this client's session, under the number this
 * client gave it. Each call is a request and a wait for its reply; a commit ends it on the server whatever its outcome,
 * and closing one not committed abandons it there.
 */
final class ClientTxn implements Txn {

    private final ClientEngine engine;
    private final ClientLink link;
    private final long within;
    private final long txn;
    private final Timestamp began;
    private final long session;
    private boolean ended;

    /** How many writes may be sent without their answers before the next waits for them. */
    static final int PIPELINE = 256;

    /** A write sent and not yet answered, and what it was, for the error that names it. */
    private record Pending(CompletableFuture<Record> reply, String what) {
    }

    private final java.util.ArrayDeque<Pending> pending = new java.util.ArrayDeque<>();

    ClientTxn(ClientEngine engine, long txn, Timestamp began, long session) {
        this.session = session;
        this.engine = engine;
        this.link = engine.link;
        this.within = engine.within;
        this.txn = txn;
        this.began = began;
    }

    /** Asks within this transaction's session, which fails at once if the link has lost it (C-6). */
    private <R extends Record> R ask(Class<R> reply, long withinMillis, java.util.function.LongFunction<Record> make) {
        return link.ask(session, reply, withinMillis, make);
    }

    /** Checks it has not ended. */
    private void live() {
        if (ended) {
            throw new EngineException("the transaction has ended");
        }
    }

    /** Checks it has not ended, and that every insert sent so far was taken: what a call other than an insert does. */
    private void open() {
        live();
        drain();
    }

    /**
     * Sends a write whose answer nobody waits for (C-11): an insert or a put, whose ID the client knows. It is
     * waited for by the transaction's next other call, in {@link #drain}; at most {@link #PIPELINE} are open at once.
     */
    private void write(String what, java.util.function.LongFunction<Record> make) {
        if (pending.size() >= PIPELINE) {
            drain();
        }
        CompletableFuture<Record> reply = link.send(session, make);
        pending.addLast(new Pending(reply, what));
        if (reply.isCompletedExceptionally()) {
            drain();
        }
    }

    /**
     * Waits for every write sent and not yet answered; the first refused is thrown, naming it. A session handles its
     * requests in order, so each is answered before anything sent after it.
     */
    private void drain() {
        EngineException first = null;
        while (!pending.isEmpty()) {
            Pending p = pending.removeFirst();
            try {
                ClientLink.await(Record.class, within, p.reply());
            } catch (EngineException e) {
                if (first == null) {
                    String why = p.what() + " failed: " + e.getMessage();
                    first = switch (e) {
                        case WriteRefused w -> new WriteRefused(p.what() + " failed", w.outcome());
                        case dev.vexelray.knowledge.api.security.AccessDenied d ->
                                new dev.vexelray.knowledge.api.security.AccessDenied(why);
                        case dev.vexelray.knowledge.api.SessionLost s ->
                                new dev.vexelray.knowledge.api.SessionLost(why);
                        case dev.vexelray.knowledge.api.NotLeader n ->
                                new dev.vexelray.knowledge.api.NotLeader(why, n.inDoubt());
                        default -> new EngineException(why);
                    };
                    first.initCause(e);
                }
            }
        }
        if (first != null) {
            throw first;
        }
    }

    @Override
    public Timestamp snapshot() {
        if (ended) {
            return began;
        }
        drain();
        return Specs.timestamp(ask(Began.class, within, id -> new Snapshot(id, within, txn)).snapshot());
    }

    // ---- rows ----

    private List<ColumnType> types(String table) {
        return engine.tableNamed(table).types();
    }

    @Override
    public Id insert(String table, Row row) {
        live();
        TableDef t = engine.tableNamed(table);
        var bytes = encode(t, row);
        if (t.extensionOf() != null) {
            // Refused by the engine, whose rows have their base's IDs; asked as before blocks, so it says why as in
            // process, a table only it writes first.
            open();
            return Specs.id(ask(dev.vexelray.knowledge.wire.Inserted.class, within,
                    id -> new Insert(id, within, txn, table, null, bytes)).rowId());
        }
        Id rowId = engine.ids.take(table);
        byte[] at = Specs.id(rowId);
        write("the insert of " + rowId + " into " + table, id -> new Insert(id, within, txn, table, at, bytes));
        return rowId;
    }

    @Override
    public void update(String table, Id rowId, Row row) {
        open();
        var bytes = encode(engine.tableNamed(table), row);
        ask(Done.class, within, id -> new Update(id, within, txn, table, Specs.id(rowId), bytes));
    }

    @Override
    public void delete(String table, Id rowId) {
        open();
        ask(Done.class, within, id -> new Delete(id, within, txn, table, Specs.id(rowId)));
    }

    @Override
    public Optional<Row> get(String table, Id rowId) {
        open();
        Got g = ask(Got.class, within, id -> new Get(id, within, txn, table, Specs.id(rowId)));
        return g.row() == null ? Optional.empty() : Optional.of(Specs.row(g.row()));
    }

    @Override
    public RowCursor scan(String table) {
        open();
        long cursor = engine.nextCursor();
        return cursor(cursor, ask(Page.class, within, id -> new Scan(id, within, txn, cursor, engine.page,
                table)));
    }

    @Override
    public RowCursor scanIndex(String index, KeyRange range) {
        open();
        TableDef t = engine.tableOfIndex(index);
        IndexDef def = t.allIndexes().stream().filter(i -> i.name().equals(index)).findFirst()
                .orElseThrow(() -> new EngineException("no index " + index));
        List<ColumnType> types = new ArrayList<>();
        for (String c : def.columns()) {
            types.add(t.columns().get(t.columnIndex(c)).type());
        }
        var spec = Specs.range(range, types);
        long cursor = engine.nextCursor();
        return cursor(cursor, ask(Page.class, within, id -> new ScanIndex(id, within, txn, cursor, engine.page,
                index, spec)));
    }

    @Override
    public RowCursor scanUnder(String table, Id ancestor) {
        open();
        long cursor = engine.nextCursor();
        return cursor(cursor, ask(Page.class, within, id -> new ScanUnder(id, within, txn, cursor, engine.page,
                table, Specs.id(ancestor))));
    }

    private RowCursor cursor(long cursor, Page first) {
        return new PageCursor(engine, session, cursor, first);
    }

    // ---- entities ----

    private static EngineException codec(Class<?> type, IllegalArgumentException e) {
        return new EngineException(type.getSimpleName() + ": " + e.getMessage(), e);
    }

    @Override
    public <T> Ref<T> newRef(EntityType<T> type) {
        live();
        engine.entities.require(type.javaType(), type);
        return Ref.of(engine.ids.take(type.table().name()));
    }

    @Override
    public <T> void put(T entity) {
        if (entity == null) {
            throw new EngineException("put(null)");
        }
        live();
        EntityType<T> type = engine.entities.typeOf(entity);
        Ref<T> ref = type.id(entity);
        if (ref == null) {
            throw new EngineException(type.javaType().getSimpleName() + " has a null @Id");
        }
        TableDef stored = engine.tableNamed(type.table().name());
        Row row;
        try {
            row = engine.entities.mapping(stored, type).toStored(type.toRow(entity));
        } catch (IllegalArgumentException e) {
            throw codec(type.javaType(), e);
        }
        var bytes = encode(stored, row);
        // An insert under the entity's own ID writes it whether or not it exists, once the server has checked that
        // the ID is one of the table's. Not waited for, as an insert is not.
        byte[] at = Specs.id(ref.id());
        write("the put of " + type.javaType().getSimpleName() + " " + ref.id(),
                id -> new Insert(id, within, txn, stored.name(), at, bytes));
    }

    private static dev.vexelray.knowledge.wire.RowBytes encode(TableDef stored, Row row) {
        try {
            stored.check(row);
            return Specs.row(stored.types(), row);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
    }

    @Override
    public <T> Optional<T> get(Ref<T> ref) {
        open();
        TableDef t = engine.tableOf(ref.id().classifier());
        EntityType<T> type = engine.entities.typeOf(t.name());
        return get(t.name(), ref.id()).map(r -> type.fromRow(ref.id(), engine.entities.mapping(t, type)
                .fromStored(r)));
    }

    @Override
    public void delete(Ref<?> ref) {
        open();
        delete(engine.tableOf(ref.id().classifier()).name(), ref.id());
    }

    @Override
    public void reparent(Ref<?> ref, Ref<?> newParent) {
        open();
        ask(Done.class, within, id -> new Reparent(id, within, txn, Specs.id(ref.id()),
                Specs.id(newParent.id())));
    }

    @Override
    public <T> List<T> under(Ref<?> ancestor, EntityType<T> type) {
        open();
        engine.entities.require(type.javaType(), type);
        TableDef stored = engine.tableNamed(type.table().name());
        Entities.Mapping mapping = engine.entities.mapping(stored, type);
        List<T> out = new ArrayList<>();
        try (RowCursor c = scanUnder(stored.name(), ancestor.id())) {
            while (c.next()) {
                out.add(type.fromRow(c.id(), mapping.fromStored(c.row())));
            }
        }
        return out;
    }

    @Override
    public <B, X extends Extension<B>> void promote(Ref<B> base, X extension) {
        if (extension == null) {
            throw new EngineException("promote to null");
        }
        open();
        ExtensionType<?, ?> type = engine.entities.extensionTypeOf(extension);
        TableDef x = engine.tableNamed(type.table().name());
        // Whether the ID is the base's is the server's to check: a role may promote with no grant on the base (M6).
        Row row;
        try {
            row = engine.entities.mapping(x, type).toStored(rowOf(type, extension));
        } catch (IllegalArgumentException e) {
            throw codec(type.javaType(), e);
        }
        var bytes = encode(x, row);
        ask(Done.class, within, id -> new Update(id, within, txn, x.name(), Specs.id(base.id()), bytes));
    }

    @SuppressWarnings("unchecked")
    private static <X extends Extension<B>, B> Row rowOf(ExtensionType<X, B> type, Object extension) {
        return type.toRow((X) extension);
    }

    @Override
    public <B, X extends Extension<B>> Optional<X> extension(Ref<B> base, ExtensionType<X, B> type) {
        open();
        engine.entities.require(type.javaType(), type);
        TableDef x = engine.tableNamed(type.table().name());
        return get(x.name(), base.id()).map(r -> type.fromRow(engine.entities.mapping(x, type).fromStored(r)));
    }

    @Override
    public <B, X extends Extension<B>> void demote(Ref<B> base, ExtensionType<X, B> type) {
        open();
        engine.entities.require(type.javaType(), type);
        delete(type.table().name(), base.id());
    }

    // ---- vectors ----

    @Override
    public void embed(String table, Id rowId, String key, Vec vec, String instruction) {
        open();
        if (vec == null) {
            throw new EngineException("embedding " + key + " of a null vector");
        }
        var spec = Specs.vec(vec);
        ask(Done.class, within, id -> new Embed(id, within, txn, table, Specs.id(rowId), key, spec,
                instruction));
    }

    @Override
    public void unembed(String table, Id rowId, String key) {
        open();
        ask(Done.class, within, id -> new Unembed(id, within, txn, table, Specs.id(rowId), key));
    }

    @Override
    public Optional<Embedded> vector(String table, Id rowId, String key) {
        open();
        return Specs.embedded(ask(VectorFound.class, within, id -> new Vector(id, within, txn, table,
                Specs.id(rowId), key)));
    }

    @Override
    public Optional<EmbeddingDef> embedding(String name) {
        open();
        return Optional.ofNullable(Specs.space(ask(Described.class, within,
                id -> new SpaceAt(id, within, txn, name)).space()));
    }

    // ---- queries ----

    @Override
    public QueryResult query(Rel query) {
        open();
        byte[] ir = Specs.ir(query);
        long cursor = engine.nextCursor();
        List<Page> pages = new ArrayList<>();
        Page p = ask(Page.class, within, id -> new dev.vexelray.knowledge.wire.Query(id, within, txn, cursor,
                engine.page, ir));
        pages.add(p);
        while (!p.last()) {
            p = PageCursor.next(engine, session, cursor);
            pages.add(p);
        }
        return Specs.result(pages);
    }

    /**
     * A typed query: run as its relational query, its entities decoded here. With one scope, the result's rows are
     * the source's stored rows; with more, the source's are its {@code <table>.<column>} columns and its IDs
     * {@code <table>.id}.
     */
    @Override
    public <T> Result<T> query(Query<T> query) {
        EntityType<T> type = query.type();
        String source = type.table().name();
        EntityType<Object> registered = engine.entities.typeOf(source);
        QueryResult r = query(query.toRel());
        TableDef stored = engine.tableNamed(source);
        Entities.Mapping mapping = engine.entities.mapping(stored, registered);
        List<T> items = new ArrayList<>();
        if (!r.ids().isEmpty() || r.rows().isEmpty()) {
            for (int i = 0; i < r.rows().size(); i++) {
                items.add(type.javaType().cast(registered.fromRow(r.ids().get(i),
                        mapping.fromStored(r.rows().get(i)))));
            }
        } else {
            int idAt = r.columns().indexOf(source + ".id");
            if (idAt < 0) {
                throw new EngineException("the query's result has no column " + source + ".id: " + r.columns());
            }
            int[] at = new int[stored.columns().size()];
            for (int i = 0; i < at.length; i++) {
                ColumnDef c = stored.columns().get(i);
                at[i] = r.columns().indexOf(source + "." + c.name());
                if (at[i] < 0) {
                    throw new EngineException("the query's result has no column " + source + "." + c.name());
                }
            }
            for (Row row : r.rows()) {
                Object[] values = new Object[at.length];
                for (int i = 0; i < at.length; i++) {
                    values[i] = row.get(at[i]);
                }
                items.add(type.javaType().cast(registered.fromRow((Id) row.get(idAt),
                        mapping.fromStored(Row.of(values)))));
            }
        }
        Map<Id, Object> fetched = new LinkedHashMap<>();
        for (Map.Entry<Id, Row> e : r.fetched().entrySet()) {
            TableDef t = engine.tableOf(e.getKey().classifier());
            EntityType<Object> ft = engine.entities.typeOf(t.name());
            fetched.put(e.getKey(), ft.fromRow(e.getKey(), engine.entities.mapping(t, ft).fromStored(e.getValue())));
        }
        return new Result<>(items, fetched, r.audit());
    }

    @Override
    public Plan explain(Rel query) {
        open();
        byte[] ir = Specs.ir(query);
        return Specs.plan(ask(Planned.class, within, id -> new Explain(id, within, txn, ir)).plan());
    }

    // ---- the end ----

    @Override
    public Outcome commit(CommitOptions options) {
        Ended e = ClientLink.await(Ended.class, within, commitRequest(options, false));
        return engine.saw(Specs.outcome(e.outcome()));
    }

    @Override
    public CompletableFuture<Outcome> commitAsync(CommitOptions options) {
        return commitRequest(options, true).thenApply(r -> engine.saw(Specs.outcome(((Ended) r).outcome())));
    }

    private CompletableFuture<Record> commitRequest(CommitOptions options, boolean async) {
        open();
        ended = true;
        CommitOptions o = options == null ? CommitOptions.none() : options;
        byte[] key = o.idempotencyKey() != null ? o.idempotencyKey() : engine.newKey();
        return link.send(session, id -> Specs.commit(id, within, txn, o, key, async));
    }

    @Override
    public void close() {
        if (ended) {
            return;
        }
        ended = true;
        pending.clear();        // abandoned with the transaction: their answers matter to nobody
        try {
            ask(Done.class, within, id -> new Abandon(id, within, txn));
        } catch (EngineException e) {
            // the link is gone, and the session with it: nothing is held for this transaction any more
        }
    }
}
