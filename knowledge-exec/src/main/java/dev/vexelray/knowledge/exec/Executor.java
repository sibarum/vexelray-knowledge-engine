package dev.vexelray.knowledge.exec;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.expr.Bindings;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.ValueOrder;
import dev.vexelray.knowledge.query.Physical;
import dev.vexelray.knowledge.query.Shape;
import dev.vexelray.knowledge.txn.Catalog;
import dev.vexelray.knowledge.txn.QueryReads;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * The executor (slice 2 plan §7.9): pull-based operators over a physical plan, run on the caller's thread through one
 * statement's reads of a transaction, so every row read is in its read set and at its snapshot. A sort holds at most
 * {@code maxRows} rows ({@link QueryTooLarge} past it); a top-k holds only its k. A fetch loads the entities its paths
 * reach from the final rows, a level at a time, after the main result.
 */
public final class Executor {

    /** The default for {@code query.maxRows} (slice 2 plan §4). */
    public static final long MAX_ROWS = 1_000_000;

    /** A source's row: an entity's ID and stored row, or a projection's row. */
    public record Bound(Id id, Shape shape, Row row) {

        Object get(String column) {
            int i = shape.index(column);
            return i >= 0 ? row.get(i) : i == -1 ? id : null;
        }
    }

    /** What a query gives: its rows, each its sources' rows by name, and what it fetched. */
    public record Output(List<Map<String, Bound>> rows, Map<String, Shape> scope, Map<Id, Row> fetched,
                         Map<Id, Catalog.Table> fetchedTables) {
    }

    private final QueryReads reads;
    private final long maxRows;

    private Executor(QueryReads reads, long maxRows) {
        this.reads = reads;
        this.maxRows = maxRows;
    }

    /** Runs {@code plan} through {@code reads}. */
    public static Output run(Physical plan, QueryReads reads, long maxRows) {
        Executor x = new Executor(reads, maxRows);
        List<Map<String, Bound>> rows = new ArrayList<>();
        for (Iterator<Map<String, Bound>> it = x.open(plan); it.hasNext(); ) {
            rows.add(it.next());
        }
        Map<Id, Row> fetched = new LinkedHashMap<>();
        Map<Id, Catalog.Table> tables = new LinkedHashMap<>();
        x.fetch(plan, rows, fetched, tables);
        return new Output(rows, plan.scope(), fetched, tables);
    }

    /** The output of a query whose result has one source, as an untyped result. */
    public static QueryResult result(Output out) {
        if (out.scope().size() != 1) {
            throw new IllegalStateException("a result of " + out.scope().size() + " sources");
        }
        Map.Entry<String, Shape> only = out.scope().entrySet().iterator().next();
        Shape s = only.getValue();
        List<Row> rows = new ArrayList<>();
        List<Id> ids = new ArrayList<>();
        for (Map<String, Bound> r : out.rows()) {
            Bound b = r.get(only.getKey());
            rows.add(b.row());
            if (s.entity()) {
                ids.add(b.id());
            }
        }
        List<ColumnType> types = s.types();
        return new QueryResult(s.names(), types, rows, ids, out.fetched());
    }

    // ---- operators ----

    private Iterator<Map<String, Bound>> open(Physical p) {
        return switch (p) {
            case Physical.Access a -> access(a);
            case Physical.Filter f -> filter(open(f.input()), f.compiled());
            case Physical.Project x -> project(x);
            case Physical.Sort s -> sort(s);
            case Physical.Limit l -> limit(open(l.input()), l.count(), l.offset());
            case Physical.Fetch f -> open(f.input());
        };
    }

    private Iterator<Map<String, Bound>> access(Physical.Access a) {
        Shape shape = a.scope().get(a.as());
        List<Map.Entry<Id, Row>> rows = switch (a.path()) {
            case Physical.TableScan s -> reads.scan(a.table());
            case Physical.IdLookup(Id id) -> {
                Row row = id == null || id.classifier() != a.table().id() ? null : reads.get(a.table(), id);
                yield row == null ? List.of() : List.of(Map.entry(id, row));
            }
            case Physical.UnderScan(Id ancestor) -> ancestor == null ? List.of() : reads.under(a.table(), ancestor);
            case Physical.IndexScan(String index, var range) -> reads.scanIndex(a.table(), index, range);
        };
        Iterator<Map.Entry<Id, Row>> it = rows.iterator();
        Iterator<Map<String, Bound>> bound = map(it, e -> Map.of(a.as(), new Bound(e.getKey(), shape, e.getValue())));
        return a.residual() == null ? bound : filter(bound, a.residual());
    }

    private static Bindings bindings(Map<String, Bound> row) {
        return (source, column) -> {
            Bound b = source.isEmpty() && row.size() == 1 ? row.values().iterator().next() : row.get(source);
            return b == null ? null : b.get(column);
        };
    }

    private static Iterator<Map<String, Bound>> filter(Iterator<Map<String, Bound>> in, Compiled predicate) {
        return new Iterator<>() {
            Map<String, Bound> next = advance();

            private Map<String, Bound> advance() {
                while (in.hasNext()) {
                    Map<String, Bound> r = in.next();
                    if (predicate.holds(bindings(r))) {
                        return r;
                    }
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Map<String, Bound> next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Map<String, Bound> r = next;
                next = advance();
                return r;
            }
        };
    }

    private Iterator<Map<String, Bound>> project(Physical.Project x) {
        Shape shape = x.scope().get(x.as());
        return map(open(x.input()), r -> {
            Bindings b = bindings(r);
            Object[] values = new Object[x.compiled().size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = x.compiled().get(i).eval(b);
            }
            return Map.of(x.as(), new Bound(null, shape, Row.of(values)));
        });
    }

    /** A row with its sort keys and arrival, so equal keys keep the order rows came in. */
    private record Keyed(Map<String, Bound> row, Object[] keys, long seq) {
    }

    private Iterator<Map<String, Bound>> sort(Physical.Sort s) {
        Comparator<Keyed> order = (a, b) -> {
            for (int i = 0; i < a.keys.length; i++) {
                int c = ValueOrder.compare(s.compiled().get(i).type(), a.keys[i], b.keys[i]);
                if (c != 0) {
                    return s.keys().get(i).descending() ? -c : c;
                }
            }
            return Long.compare(a.seq, b.seq);
        };
        long k = s.topK() < 0 ? Long.MAX_VALUE : s.topK();
        if (k == 0) {
            return Collections.emptyIterator();
        }
        if (s.topK() >= 0 && k > maxRows) {
            throw new QueryTooLarge("a top-" + k + " holds more than " + maxRows + " rows");
        }
        // The worst row kept is at the head of a reversed heap, and drops out when a better one arrives.
        PriorityQueue<Keyed> kept = new PriorityQueue<>(order.reversed());
        long seq = 0;
        for (Iterator<Map<String, Bound>> it = open(s.input()); it.hasNext(); ) {
            Map<String, Bound> r = it.next();
            Bindings b = bindings(r);
            Object[] keys = new Object[s.compiled().size()];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = s.compiled().get(i).eval(b);
            }
            kept.add(new Keyed(r, keys, seq++));
            if (kept.size() > k) {
                kept.poll();
            }
            if (kept.size() > maxRows) {
                throw new QueryTooLarge("a sort holds more than " + maxRows + " rows");
            }
        }
        List<Keyed> sorted = new ArrayList<>(kept);
        sorted.sort(order);
        return map(sorted.iterator(), Keyed::row);
    }

    private static Iterator<Map<String, Bound>> limit(Iterator<Map<String, Bound>> in, long count, long offset) {
        for (long i = 0; i < offset && in.hasNext(); i++) {
            in.next();
        }
        return new Iterator<>() {
            long left = count;

            @Override
            public boolean hasNext() {
                return left > 0 && in.hasNext();
            }

            @Override
            public Map<String, Bound> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                left--;
                return in.next();
            }
        };
    }

    private static <A, B> Iterator<B> map(Iterator<A> in, java.util.function.Function<A, B> f) {
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return in.hasNext();
            }

            @Override
            public B next() {
                return f.apply(in.next());
            }
        };
    }

    // ---- fetch ----

    /** Loads, for every fetch in the plan, what its paths reach from the final rows: one level at a time. */
    private void fetch(Physical p, List<Map<String, Bound>> rows, Map<Id, Row> fetched, Map<Id, Catalog.Table> tables) {
        switch (p) {
            case Physical.Fetch f -> {
                for (Physical.FetchPath path : f.paths()) {
                    List<Bound> level = new ArrayList<>();
                    for (Map<String, Bound> r : rows) {
                        level.add(r.get(path.source()));
                    }
                    for (int i = 0; i < path.references().size(); i++) {
                        Catalog.Table target = path.tables().get(i);
                        Shape shape = Shape.of(target);
                        List<Bound> next = new ArrayList<>();
                        java.util.Set<Id> seen = new java.util.HashSet<>();
                        for (Bound b : level) {
                            if (b != null && b.get(path.references().get(i)) instanceof Id id && seen.add(id)) {
                                Row row = fetched.containsKey(id) ? fetched.get(id) : reads.get(target, id);
                                if (row != null) {
                                    fetched.put(id, row);
                                    tables.put(id, target);
                                    next.add(new Bound(id, shape, row));
                                }
                            }
                        }
                        level = next;
                    }
                }
                fetch(f.input(), rows, fetched, tables);
            }
            case Physical.Filter f -> fetch(f.input(), rows, fetched, tables);
            case Physical.Project x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Sort s -> fetch(s.input(), rows, fetched, tables);
            case Physical.Limit l -> fetch(l.input(), rows, fetched, tables);
            case Physical.Access a -> {
            }
        }
    }
}
