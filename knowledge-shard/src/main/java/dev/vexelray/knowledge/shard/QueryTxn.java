package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Extension;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.AuditRecord;
import dev.vexelray.knowledge.api.query.AuditSink;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.query.Result;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.exec.Executor;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.query.Physical;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.txn.QueryReads;
import dev.vexelray.knowledge.txn.Shard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * A shard's transaction with queries (slice 2 plan §6, §7.9): everything else is the transaction's own; a query is
 * planned against the catalog at one statement's snapshot and run through that statement's reads.
 */
final class QueryTxn implements Txn {

    private final Txn txn;
    private final Planner.Chooser chooser;
    private final AuditSink sink;
    private final long maxRows;

    QueryTxn(Txn txn, Planner.Chooser chooser, AuditSink sink, long maxRows) {
        this.maxRows = maxRows;
        this.txn = txn;
        this.chooser = chooser;
        this.sink = sink;
    }

    /** The number of the priority transaction it is, or -1. */
    long priority() {
        return Shard.priority(txn);
    }

    /** A query run, with its audit record, which has gone to the sink. */
    private record Ran(Executor.Output out, QueryReads reads, AuditRecord audit) {
    }

    private Ran run(Rel query) {
        long start = System.nanoTime();
        QueryReads reads = Shard.reads(txn);
        Physical plan = Planner.plan(query, reads.schema(), reads::indexes, chooser, reads.vectorPlugins(), reads.access());
        Executor.Output out = Executor.run(plan, reads, maxRows);
        AuditRecord audit = new AuditRecord(IrText.print(query), reads.at(), Planner.explain(plan), out.indexes(),
                out.operators(), out.rows().size(), System.nanoTime() - start, out.adjacencyReads(), out.vectors());
        if (sink != null) {
            sink.record(audit);
        }
        return new Ran(out, reads, audit);
    }

    @Override
    public QueryResult query(Rel query) {
        Ran ran = run(query);
        return Executor.result(ran.out(), ran.audit());
    }

    @Override
    public <T> Result<T> query(Query<T> query) {
        Ran ran = run(query.toRel());
        QueryReads reads = ran.reads();
        Executor.Output out = ran.out();
        String source = query.type().table().name();
        List<T> items = new ArrayList<>();
        for (Map<String, Executor.Bound> row : out.rows()) {
            Executor.Bound b = row.get(source);
            items.add(query.type().javaType().cast(reads.entity(b.shape().table(), b.id(), b.row())));
        }
        Map<Id, Object> fetched = new LinkedHashMap<>();
        for (Map.Entry<Id, Row> e : out.fetched().entrySet()) {
            fetched.put(e.getKey(), reads.entity(out.fetchedTables().get(e.getKey()), e.getKey(), e.getValue()));
        }
        return new Result<>(items, fetched, ran.audit());
    }

    @Override
    public Plan explain(Rel query) {
        QueryReads reads = Shard.reads(txn);
        return Planner.explain(Planner.plan(query, reads.schema(), reads::indexes, chooser, reads.vectorPlugins(), reads.access()));
    }

    // ---- the transaction's own ----

    @Override
    public Timestamp snapshot() {
        return txn.snapshot();
    }

    @Override
    public Id insert(String table, Row row) {
        return txn.insert(table, row);
    }

    @Override
    public void update(String table, Id id, Row row) {
        txn.update(table, id, row);
    }

    @Override
    public void delete(String table, Id id) {
        txn.delete(table, id);
    }

    @Override
    public Optional<Row> get(String table, Id id) {
        return txn.get(table, id);
    }

    @Override
    public RowCursor scan(String table) {
        return txn.scan(table);
    }

    @Override
    public RowCursor scanIndex(String index, KeyRange range) {
        return txn.scanIndex(index, range);
    }

    @Override
    public <T> Ref<T> newRef(EntityType<T> type) {
        return txn.newRef(type);
    }

    @Override
    public <T> void put(T entity) {
        txn.put(entity);
    }

    @Override
    public <T> Optional<T> get(Ref<T> ref) {
        return txn.get(ref);
    }

    @Override
    public void delete(Ref<?> ref) {
        txn.delete(ref);
    }

    @Override
    public void reparent(Ref<?> ref, Ref<?> newParent) {
        txn.reparent(ref, newParent);
    }

    @Override
    public <T> List<T> under(Ref<?> ancestor, EntityType<T> type) {
        return txn.under(ancestor, type);
    }

    @Override
    public RowCursor scanUnder(String table, Id ancestor) {
        return txn.scanUnder(table, ancestor);
    }

    @Override
    public <B, X extends Extension<B>> void promote(Ref<B> base, X extension) {
        txn.promote(base, extension);
    }

    @Override
    public <B, X extends Extension<B>> Optional<X> extension(Ref<B> base, ExtensionType<X, B> type) {
        return txn.extension(base, type);
    }

    @Override
    public <B, X extends Extension<B>> void demote(Ref<B> base, ExtensionType<X, B> type) {
        txn.demote(base, type);
    }

    @Override
    public void embed(String table, Id id, String key, Vec vec, String instruction) {
        txn.embed(table, id, key, vec, instruction);
    }

    @Override
    public void unembed(String table, Id id, String key) {
        txn.unembed(table, id, key);
    }

    @Override
    public Optional<Embedded> vector(String table, Id id, String key) {
        return txn.vector(table, id, key);
    }

    @Override
    public Optional<EmbeddingDef> embedding(String name) {
        return txn.embedding(name);
    }

    @Override
    public Outcome commit(CommitOptions options) {
        return txn.commit(options);
    }

    @Override
    public CompletableFuture<Outcome> commitAsync(CommitOptions options) {
        return txn.commitAsync(options);
    }

    @Override
    public void close() {
        txn.close();
    }
}
