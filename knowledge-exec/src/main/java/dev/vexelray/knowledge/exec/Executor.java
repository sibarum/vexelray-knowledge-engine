package dev.vexelray.knowledge.exec;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.query.AuditRecord;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.expr.Bindings;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.ValueOrder;
import dev.vexelray.knowledge.query.Physical;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.query.Shape;
import dev.vexelray.knowledge.query.Spaces;
import dev.vexelray.knowledge.txn.Catalog;
import dev.vexelray.knowledge.txn.QueryReads;
import dev.vexelray.knowledge.vector.Elements;
import dev.vexelray.knowledge.vector.Scoring;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.function.Function;

/**
 * The executor (slice 2 plan §7.9): pull-based operators over a physical plan, run on the caller's thread through one
 * statement's reads of a transaction, so every row read is in its read set and at its snapshot. A sort holds at most
 * {@code maxRows} rows ({@link QueryTooLarge} past it), a top-k only its k, a hash join's build side and a grouping's
 * groups at most {@code maxRows}. A fetch loads the entities its paths reach from the final rows, a level at a time,
 * after the main result. Each operator counts its rows and time, for the audit record.
 *
 * <p>A hop reads each leg's adjacency path per input row and looks each far node up once per query; a distinct holds
 * at most {@code maxRows} keys, a reach at most {@code maxRows} visited nodes per start. The audit record counts the adjacency reads.
 *
 * <p>A row is each source's row by name; a source a left join or follow found nothing for is bound to {@code null},
 * and reads as all nulls.
 */
public final class Executor {

    /** The default for {@code query.maxRows} (slice 2 plan §4). */
    public static final long MAX_ROWS = 1_000_000;

    /** A source's row: an entity's ID and stored row, or a projection's or grouping's row. */
    public record Bound(Id id, Shape shape, Row row) {

        Object get(String column) {
            int i = shape.index(column);
            return i >= 0 ? row.get(i) : i == -1 ? id : null;
        }
    }

    /**
     * What a query gives: its rows, each its sources' rows by name, what it fetched, and each operator's rows and time
     * in the plan's pre-order.
     */
    public record Output(List<Map<String, Bound>> rows, Map<String, Shape> scope, Map<Id, Row> fetched,
                         Map<Id, Catalog.Table> fetchedTables, List<AuditRecord.OperatorStats> operators,
                         List<String> indexes, long adjacencyReads, List<String> vectors) {
    }

    private final QueryReads reads;
    private final long maxRows;
    private final List<String> names = new ArrayList<>();
    private final List<long[]> stats = new ArrayList<>();
    private final List<String> indexes = new ArrayList<>();
    private long adjacencyReads;
    /** Each vector search's line for the audit record. */
    private final List<String> vectors = new ArrayList<>();
    /** Each vector read, by vector table id and entity ID; null for none. */
    private final Map<Integer, Map<Id, Stored>> vectorCache = new HashMap<>();
    /** Each space a similarity names, resolved at the snapshot. */
    private final Map<String, EmbeddingDef> spaces = new HashMap<>();
    /** Each query vector's coefficient. */
    private final Map<Vec, Float> coefficients = new java.util.IdentityHashMap<>();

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
        List<AuditRecord.OperatorStats> ops = new ArrayList<>();
        for (int i = 0; i < x.names.size(); i++) {
            ops.add(new AuditRecord.OperatorStats(x.names.get(i), x.stats.get(i)[0], x.stats.get(i)[1]));
        }
        return new Output(rows, plan.scope(), fetched, tables, ops, x.indexes, x.adjacencyReads, x.vectors);
    }

    /**
     * The output as an untyped result: one source's columns as they are, or, over several, each source's ID (if an
     * entity) and columns as {@code <source>.<column>}.
     */
    public static QueryResult result(Output out, AuditRecord audit) {
        List<String> columns = new ArrayList<>();
        List<ColumnType> types = new ArrayList<>();
        boolean one = out.scope().size() == 1;
        Shape only = one ? out.scope().values().iterator().next() : null;
        for (Map.Entry<String, Shape> e : out.scope().entrySet()) {
            Shape s = e.getValue();
            if (!one && s.entity() && s.index(Shape.ID) == -1) {
                columns.add(e.getKey() + "." + Shape.ID);
                types.add(ColumnType.ID);
            }
            for (int i = 0; i < s.names().size(); i++) {
                columns.add(one ? s.names().get(i) : e.getKey() + "." + s.names().get(i));
                types.add(s.types().get(i));
            }
        }
        List<Row> rows = new ArrayList<>();
        List<Id> ids = new ArrayList<>();
        for (Map<String, Bound> r : out.rows()) {
            if (one) {
                Bound b = r.values().iterator().next();
                rows.add(b.row());
                if (only.entity()) {
                    ids.add(b.id());
                }
                continue;
            }
            List<Object> values = new ArrayList<>();
            for (Map.Entry<String, Shape> e : out.scope().entrySet()) {
                Shape s = e.getValue();
                Bound b = r.get(e.getKey());
                if (s.entity() && s.index(Shape.ID) == -1) {
                    values.add(b == null ? null : b.id());
                }
                for (int i = 0; i < s.names().size(); i++) {
                    values.add(b == null ? null : b.row().get(i));
                }
            }
            rows.add(Row.of(values));
        }
        return new QueryResult(columns, types, rows, ids, out.fetched(), audit);
    }

    // ---- operators ----

    private Iterator<Map<String, Bound>> open(Physical p) {
        int at = names.size();
        names.add(operator(p));
        stats.add(new long[2]);
        Iterator<Map<String, Bound>> it = switch (p) {
            case Physical.Access a -> access(a);
            case Physical.Filter f -> filter(open(f.input()), f.compiled());
            case Physical.Project x -> project(x);
            case Physical.Sort s -> sort(s);
            case Physical.Limit l -> limit(open(l.input()), l.count(), l.offset());
            case Physical.Fetch f -> open(f.input());
            case Physical.HashJoin j -> hashJoin(j);
            case Physical.Follow f -> follow(f);
            case Physical.Extension x -> extension(x);
            case Physical.Group g -> group(g);
            case Physical.Expand x -> expand(x);
            case Physical.Distinct x -> distinct(x);
            case Physical.Reach x -> reach(x);
            case Physical.Nearest x -> nearest(x);
        };
        return counted(it, stats.get(at));
    }

    private static String operator(Physical p) {
        return switch (p) {
            case Physical.Access a -> "access " + a.table().def().name() + " as " + a.as();
            case Physical.Filter f -> "filter";
            case Physical.Project x -> "project as " + x.as();
            case Physical.Sort s -> s.topK() < 0 ? "sort" : "top-k " + s.topK();
            case Physical.Limit l -> "limit";
            case Physical.Fetch f -> "fetch";
            case Physical.HashJoin j -> "hash-join " + j.kind().name().toLowerCase(Locale.ROOT);
            case Physical.Follow f -> "follow " + f.source() + "." + f.column();
            case Physical.Extension x -> (x.with() ? "with " : "without ") + x.extension().def().name();
            case Physical.Group g -> "group as " + g.as();
            case Physical.Expand x -> "expand " + x.source() + " " + x.graph() + " as " + x.nodeAs();
            case Physical.Distinct x -> "distinct";
            case Physical.Reach x -> "reach " + x.source() + " " + x.graph() + " as " + x.nodeAs();
            case Physical.Nearest x -> "nearest " + x.source() + " " + x.space().key();
        };
    }

    /** {@code in}, counting its rows and the time spent producing them into {@code stat}. */
    private static Iterator<Map<String, Bound>> counted(Iterator<Map<String, Bound>> in, long[] stat) {
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                long t = System.nanoTime();
                try {
                    return in.hasNext();
                } finally {
                    stat[1] += System.nanoTime() - t;
                }
            }

            @Override
            public Map<String, Bound> next() {
                long t = System.nanoTime();
                try {
                    Map<String, Bound> r = in.next();
                    stat[0]++;
                    return r;
                } finally {
                    stat[1] += System.nanoTime() - t;
                }
            }
        };
    }

    private static Map<String, Bound> row(String source, Bound b) {
        Map<String, Bound> m = new LinkedHashMap<>();
        m.put(source, b);
        return m;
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
            case Physical.IndexScan(String index, var range) -> {
                indexes.add(index);
                yield reads.scanIndex(a.table(), index, range);
            }
            case Physical.Adjacency x -> throw new IllegalStateException("an adjacency path on a scan");
            case Physical.VectorPath x -> throw new IllegalStateException("a vector path on a scan");
        };
        Iterator<Map<String, Bound>> bound = map(rows.iterator(),
                e -> row(a.as(), new Bound(e.getKey(), shape, e.getValue())));
        return a.residual() == null ? bound : filter(bound, a.residual());
    }

    /** A row's values for its expressions, its similarities scored by its entities' vectors. */
    private Bindings bindings(Map<String, Bound> row) {
        return new Bindings() {
            @Override
            public Object valueOf(String source, String column) {
                Bound b = source.isEmpty() && row.size() == 1 ? row.values().iterator().next() : row.get(source);
                return b == null ? null : b.get(column);
            }

            @Override
            public Object similarity(Expr.Similarity s) {
                return Executor.this.similarity(s, row.get(s.source()));
            }
        };
    }

    private Iterator<Map<String, Bound>> filter(Iterator<Map<String, Bound>> in, Compiled predicate) {
        return flatMap(in, r -> predicate.holds(bindings(r)) ? List.of(r) : List.of());
    }

    private Iterator<Map<String, Bound>> project(Physical.Project x) {
        Shape shape = x.scope().get(x.as());
        return map(open(x.input()), r -> {
            Bindings b = bindings(r);
            Object[] values = new Object[x.compiled().size()];
            for (int i = 0; i < values.length; i++) {
                values[i] = x.compiled().get(i).eval(b);
            }
            return row(x.as(), new Bound(null, shape, Row.of(values)));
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

    // ---- joins ----

    /**
     * A value as a hash key, so that keys are equal exactly when {@code =} holds: converted to the type the pair
     * compares as, then encoded with the order-preserving key encoding, under which equal values (1.0 and 1.00) have
     * equal bytes. A {@code json} value is its own key, being canonical. Null if the value is null.
     */
    static Object key(ColumnType as, ColumnType type, Object v) {
        if (v == null) {
            return null;
        }
        if (as == ColumnType.JSON) {
            return v;
        }
        Object c = v;
        if (as != type) {
            c = switch (as) {
                case INT8 -> ((Number) v).longValue();
                case DECIMAL -> v instanceof BigDecimal d ? d : BigDecimal.valueOf(((Number) v).longValue());
                case FLOAT8 -> ((Number) v).doubleValue();
                default -> v;
            };
        }
        return ByteBuffer.wrap(Keys.encode(List.of(as), Arrays.asList(c)));
    }

    /** A row's join key, or {@code null} if any part is null, which matches nothing. */
    private List<Object> joinKey(List<Compiled> keys, List<ColumnType> types, Map<String, Bound> row) {
        Bindings b = bindings(row);
        List<Object> out = new ArrayList<>(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            Object k = key(types.get(i), keys.get(i).type(), keys.get(i).eval(b));
            if (k == null) {
                return null;
            }
            out.add(k);
        }
        return out;
    }

    private static Map<String, Bound> merged(Map<String, Bound> left, Map<String, Bound> right,
                                             Map<String, Shape> rightScope) {
        Map<String, Bound> m = new LinkedHashMap<>(left);
        if (right == null) {
            for (String s : rightScope.keySet()) {
                m.put(s, null);
            }
        } else {
            m.putAll(right);
        }
        return m;
    }

    private Iterator<Map<String, Bound>> hashJoin(Physical.HashJoin j) {
        Iterator<Map<String, Bound>> leftRows = open(j.left());
        Iterator<Map<String, Bound>> rightRows = open(j.right());
        Iterator<Map<String, Bound>> buildRows = j.buildLeft() ? leftRows : rightRows;
        List<Compiled> buildKeys = j.buildLeft() ? j.leftKeys() : j.rightKeys();
        List<Compiled> probeKeys = j.buildLeft() ? j.rightKeys() : j.leftKeys();
        Map<List<Object>, List<Map<String, Bound>>> table = new HashMap<>();
        long held = 0;
        while (buildRows.hasNext()) {
            Map<String, Bound> r = buildRows.next();
            List<Object> k = joinKey(buildKeys, j.keyTypes(), r);
            if (k != null) {
                table.computeIfAbsent(k, x -> new ArrayList<>()).add(r);
                if (++held > maxRows) {
                    throw new QueryTooLarge("a hash join builds more than " + maxRows + " rows");
                }
            }
        }
        Iterator<Map<String, Bound>> probe = j.buildLeft() ? rightRows : leftRows;
        return flatMap(probe, p -> {
            List<Object> k = joinKey(probeKeys, j.keyTypes(), p);
            List<Map<String, Bound>> matches = k == null ? List.of() : table.getOrDefault(k, List.of());
            List<Map<String, Bound>> out = new ArrayList<>();
            for (Map<String, Bound> m : matches) {
                Map<String, Bound> both = j.buildLeft() ? merged(m, p, null) : merged(p, m, null);
                if (j.residual() == null || j.residual().holds(bindings(both))) {
                    out.add(both);
                }
            }
            if (out.isEmpty() && j.kind() == Rel.JoinKind.LEFT) {
                out.add(merged(p, null, j.right().scope()));
            }
            return out;
        });
    }

    private Iterator<Map<String, Bound>> follow(Physical.Follow f) {
        Shape shape = f.scope().get(f.as());
        Map<Id, Row> seen = new HashMap<>();
        return flatMap(open(f.input()), r -> {
            Bound b = r.get(f.source());
            Row target = null;
            if (b != null && b.get(f.column()) instanceof Id id) {
                target = seen.containsKey(id) ? seen.get(id) : reads.get(f.target(), id);
                seen.put(id, target);
                if (target != null) {
                    Map<String, Bound> m = new LinkedHashMap<>(r);
                    m.put(f.as(), new Bound(id, shape, target));
                    return List.of(m);
                }
            }
            if (f.kind() == Rel.JoinKind.INNER) {
                return List.of();
            }
            Map<String, Bound> m = new LinkedHashMap<>(r);
            m.put(f.as(), null);
            return List.of(m);
        });
    }

    private Iterator<Map<String, Bound>> extension(Physical.Extension x) {
        Shape shape = x.with() ? x.scope().get(x.as()) : null;
        return flatMap(open(x.input()), r -> {
            Bound b = r.get(x.source());
            Row ext = b == null ? null : reads.get(x.extension(), b.id());
            if (!x.with()) {
                return ext == null ? List.of(r) : List.of();
            }
            if (ext == null) {
                return List.of();
            }
            Map<String, Bound> m = new LinkedHashMap<>(r);
            m.put(x.as(), new Bound(b.id(), shape, ext));
            return List.of(m);
        });
    }

    // ---- traversals ----

    /**
     * One edge at a node: the edge's row ({@code null} for a reference), the far node's ID, and its row when the read
     * gave it (a referring row), else {@code null}, to be looked up.
     */
    private record Adjacent(Map.Entry<Id, Row> edge, Id far, Row farRow) {
    }

    /**
     * The edges of one leg at node {@code b}, in adjacency order: one adjacency read. An in-leg that a {@code BOTH}
     * step also follows out skips the edges whose far end is the node itself, so a self-loop counts once.
     */
    private List<Adjacent> adjacent(Physical.Leg l, Bound b) {
        adjacencyReads++;
        if (l.path() instanceof Physical.ByColumn(String column)) {
            return b.get(column) instanceof Id id ? List.of(new Adjacent(null, id, null)) : List.of();
        }
        List<Map.Entry<Id, Row>> edges = switch (l.path()) {
            case Physical.BySubtree s -> reads.under(l.table(), b.id());
            case Physical.ByReverseIndex(String index) -> {
                if (!indexes.contains(index)) {
                    indexes.add(index);
                }
                yield reads.scanIndex(l.table(), index, KeyRange.equal(b.id()));
            }
            case Physical.ByColumn c -> throw new IllegalStateException();
        };
        int farColumn = l.far() == null ? -1 : l.table().def().columnIndex(l.far());
        List<Adjacent> out = new ArrayList<>(edges.size());
        for (Map.Entry<Id, Row> e : edges) {
            Id farId = farColumn < 0 ? e.getKey() : (Id) e.getValue().get(farColumn);
            if (farId == null || l.skipLoops() && farId.equals(b.id())) {
                continue;
            }
            out.add(new Adjacent(l.reference() ? null : e, farId, farColumn < 0 ? e.getValue() : null));
        }
        return out;
    }

    /**
     * A hop (slice 3 plan §7.6): per input row, each leg's edges at the source node, in leg order. The far node is
     * looked up once per ID per query.
     */
    private Iterator<Map<String, Bound>> expand(Physical.Expand x) {
        Shape nodeShape = x.scope().get(x.nodeAs());
        Shape edgeShape = x.edgeAs() == null ? null : x.scope().get(x.edgeAs());
        Map<Id, Row> far = new HashMap<>();
        return flatMap(open(x.input()), r -> {
            Bound b = r.get(x.source());
            List<Map<String, Bound>> out = new ArrayList<>();
            for (Physical.Leg l : b == null ? List.<Physical.Leg>of() : x.legs()) {
                for (Adjacent a : adjacent(l, b)) {
                    Row target = a.farRow() != null ? a.farRow() : lookup(far, l.farTable(), a.far());
                    if (target != null) {
                        Bound edge = edgeShape == null || a.edge() == null ? null
                                : new Bound(a.edge().getKey(), edgeShape, a.edge().getValue());
                        out.add(hop(r, x, edge, edgeShape, new Bound(a.far(), nodeShape, target)));
                    }
                }
            }
            if (out.isEmpty() && x.kind() == Rel.JoinKind.LEFT) {
                out.add(hop(r, x, null, edgeShape, null));
            }
            return out;
        });
    }

    /**
     * A reach (slice 3 plan §7.6): per input row, breadth first from the source node: a frontier and a visited set,
     * depth by depth to {@code max}. A node is visited when first reached, so it is expanded at most once and each
     * leg's adjacency read at most once per start; it is emitted if its depth is in {@code [min, max]}, in
     * breadth-first order. The visited set holds at most {@code maxRows} nodes per start, {@link QueryTooLarge} past
     * it. A start that is null (after a left hop) reaches nothing.
     */
    private Iterator<Map<String, Bound>> reach(Physical.Reach x) {
        Shape nodeShape = x.scope().get(x.nodeAs());
        Shape depthShape = x.depthAs() == null ? null : x.scope().get(x.depthAs());
        Map<Id, Row> far = new HashMap<>();
        return flatMap(open(x.input()), r -> {
            Bound start = r.get(x.source());
            List<Map<String, Bound>> out = new ArrayList<>();
            if (start == null) {
                return out;
            }
            java.util.Set<Id> visited = new java.util.HashSet<>();
            visited.add(start.id());
            if (x.min() == 0) {
                out.add(reached(r, x, new Bound(start.id(), nodeShape, start.row()), 0, depthShape));
            }
            List<Bound> frontier = List.of(start);
            for (int depth = 1; depth <= x.max() && !frontier.isEmpty(); depth++) {
                List<Bound> next = new ArrayList<>();
                for (Bound n : frontier) {
                    for (Physical.Leg l : x.legs()) {
                        for (Adjacent a : adjacent(l, n)) {
                            if (visited.contains(a.far())) {
                                continue;
                            }
                            Row row = a.farRow() != null ? a.farRow() : lookup(far, l.farTable(), a.far());
                            if (row == null) {
                                continue;
                            }
                            visited.add(a.far());
                            if (visited.size() > maxRows) {
                                throw new QueryTooLarge("a reach visits more than " + maxRows + " nodes from one start");
                            }
                            Bound reachedNode = new Bound(a.far(), nodeShape, row);
                            next.add(reachedNode);
                            if (depth >= x.min()) {
                                out.add(reached(r, x, reachedNode, depth, depthShape));
                            }
                        }
                    }
                }
                frontier = next;
            }
            return out;
        });
    }

    private static Map<String, Bound> reached(Map<String, Bound> r, Physical.Reach x, Bound node, int depth,
                                              Shape depthShape) {
        Map<String, Bound> m = new LinkedHashMap<>(r);
        m.put(x.nodeAs(), node);
        if (depthShape != null) {
            m.put(x.depthAs(), new Bound(null, depthShape, Row.of(depth)));
        }
        return m;
    }

    private static Map<String, Bound> hop(Map<String, Bound> r, Physical.Expand x, Bound edge, Shape edgeShape,
                                          Bound node) {
        Map<String, Bound> m = new LinkedHashMap<>(r);
        if (edgeShape != null) {
            m.put(x.edgeAs(), edge);
        }
        m.put(x.nodeAs(), node);
        return m;
    }

    /** Row {@code id} of {@code t}, read once per query; {@code null} if it is not one of {@code t}'s. */
    private Row lookup(Map<Id, Row> cache, Catalog.Table t, Id id) {
        if (id.classifier() != t.id()) {
            return null;
        }
        if (cache.containsKey(id)) {
            return cache.get(id);
        }
        Row row = reads.get(t, id);
        cache.put(id, row);
        return row;
    }

    /** The first row of each distinct key tuple, keys hashed as join keys are, nulls equal; at most maxRows kept. */
    private Iterator<Map<String, Bound>> distinct(Physical.Distinct x) {
        java.util.Set<List<Object>> seen = new java.util.HashSet<>();
        return flatMap(open(x.input()), r -> {
            Bindings b = bindings(r);
            List<Object> key = new ArrayList<>(x.compiled().size());
            for (Compiled c : x.compiled()) {
                key.add(key(c.type(), c.type(), c.eval(b)));
            }
            if (!seen.add(key)) {
                return List.of();
            }
            if (seen.size() > maxRows) {
                throw new QueryTooLarge("a distinct holds more than " + maxRows + " keys");
            }
            return List.of(r);
        });
    }

    // ---- vectors (slice 4 plan §7.4, §7.7) ----

    /** A stored vector, its stored coefficient, and the digest of what it was computed from, with its instruction. */
    private record Stored(Vec vec, float coef, String instruction, long digest) {
    }

    /** Entity {@code id}'s vector in the vector table {@code vectors}, read once per query; null if it has none. */
    private Stored vector(EmbeddingDef space, Catalog.Table vectors, Id id) {
        Map<Id, Stored> cache = vectorCache.computeIfAbsent(vectors.id(), x -> new HashMap<>());
        if (cache.containsKey(id)) {
            return cache.get(id);
        }
        Stored v = stored(space, reads.get(vectors, id));
        cache.put(id, v);
        return v;
    }

    private static Stored stored(EmbeddingDef space, Row row) {
        return row == null ? null : new Stored(Elements.decode(space.type(), space.dims(), (byte[]) row.get(0)),
                (float) (double) (Double) row.get(1), (String) row.get(2), (long) row.get(3));
    }

    /**
     * {@code stored} scored against {@code query} in {@code mode}: {@code score(stored, query)} with the stored
     * coefficients, as the reference kernels give it; NaN where the mode gives a zero vector none.
     */
    private float score(ScoreMode mode, Stored stored, Vec query) {
        float qc = coefficients.computeIfAbsent(query, Scoring::coefficient);
        return Scoring.score(mode, stored.vec(), stored.coef(), query, qc);
    }

    /** A similarity for the entity bound as {@code b}: its score, or null if it has no vector or no score. */
    private Object similarity(Expr.Similarity s, Bound b) {
        if (b == null) {
            return null;
        }
        EmbeddingDef space = spaces.computeIfAbsent(s.space(), name -> Spaces.resolve(reads.schema(), name));
        String table = b.shape().table().def().name();
        Catalog.Table vectors = reads.schema().table(space.storage(table))
                .orElseThrow(() -> new EngineException("no vector table " + space.storage(table)));
        Stored v = vector(space, vectors, b.id());
        if (v == null) {
            return null;
        }
        float score = score(s.mode(), v, s.query());
        return Float.isNaN(score) ? null : (double) score;
    }

    /** A candidate of a nearest: its row, its entity's ID, its score, and when it came. */
    private record Scored(Map<String, Bound> row, Id id, float score, long seq) {
    }

    /**
     * A nearest (slice 4 plan §7.4, §7.7): every candidate scored exactly, the best {@code k} kept in a bounded heap.
     * Flat by its input's rows, or by every vector of the space's table; or by an HNSW graph's answers and the tail it
     * left out, each re-read at the snapshot and re-scored. A graph that cannot answer at the snapshot, or whose answers
     * leave fewer than {@code k}, gives way to the flat input: a filter never quietly shrinks a result.
     */
    private Iterator<Map<String, Bound>> nearest(Physical.Nearest n) {
        if (n.k() > maxRows) {
            throw new QueryTooLarge("a nearest " + n.k() + " holds more than " + maxRows + " rows");
        }
        String path = Planner.describe(n.path(), n);
        List<Scored> best;
        if (n.path() instanceof Physical.IndexSearch h) {
            Ranked r = indexSearch(n, h);
            if (r == null) {
                path += ", fell back to flat input: no index at this snapshot";
                best = rank(n, open(n.input())).best();
            } else if (r.best().size() < n.k()) {
                path += ", fell back to flat input: " + r.best().size() + " of " + n.k() + " found";
                best = rank(n, open(n.input())).best();
            } else {
                best = r.best();
                path += ": " + r.scored() + " scored, tail " + lastTail;
            }
        } else {
            Ranked r = rank(n, n.path() instanceof Physical.FlatSpace ? flatSpace(n) : open(n.input()));
            best = r.best();
            path += ": " + r.scored() + " scored";
        }
        if (!path.contains(" scored")) {
            path += ": " + scoredLast + " scored";
        }
        vectors.add(n.space().key() + " " + n.mode().text() + " " + path + coverage(n, best));
        Shape scoreShape = n.scoreAs() == null ? null : n.scope().get(n.scoreAs());
        return map(best.iterator(), s -> {
            if (scoreShape == null) {
                return s.row();
            }
            Map<String, Bound> m = new LinkedHashMap<>(s.row());
            m.put(n.scoreAs(), new Bound(null, scoreShape, Row.of((double) s.score())));
            return m;
        });
    }

    /**
     * What the audit line says of an asynchronous version (slice 6 plan P-13): how far it is covered at the snapshot, and
     * how many of the {@code best} have a vector of sources they no longer have.
     */
    private String coverage(Physical.Nearest n, List<Scored> best) {
        if (n.space().synchronous()) {
            return "";
        }
        long stale = best.stream().filter(s -> {
            Bound b = s.row().get(n.source());
            Stored v = vector(n.space(), n.vectors(), s.id());
            return v.digest() != QueryReads.digest(n.space(), b.shape().table().def(), b.row(), v.instruction());
        }).count();
        dev.vexelray.knowledge.api.Timestamp covered = reads.covered(n.space());
        return (covered == null ? "" : covered.equals(dev.vexelray.knowledge.api.Timestamp.ZERO) ? ", not covered yet"
                : ", covered to " + covered) + ", " + stale + " of " + best.size() + " stale";
    }

    /** A nearest's best rows, best first, and how many vectors it scored. */
    private record Ranked(List<Scored> best, long scored) {
    }

    /** How many vectors the last ranking scored, for the audit line. */
    private long scoredLast;

    /** The best {@code k} of {@code rows} by their source's vector, scored exactly; ties by ID, then arrival. */
    private Ranked rank(Physical.Nearest n, Iterator<Map<String, Bound>> rows) {
        ScoreMode mode = n.mode();
        Comparator<Scored> order = order(mode);
        PriorityQueue<Scored> kept = new PriorityQueue<>(order.reversed());
        long scored = 0;
        long seq = 0;
        while (rows.hasNext()) {
            Map<String, Bound> r = rows.next();
            Bound b = r.get(n.source());
            Stored v = b == null ? null : vector(n.space(), n.vectors(), b.id());
            if (v == null) {
                continue;
            }
            scored++;
            float score = score(mode, v, n.query());
            if (Float.isNaN(score)) {
                continue;
            }
            kept.add(new Scored(r, b.id(), score, seq++));
            if (kept.size() > n.k()) {
                kept.poll();
            }
        }
        List<Scored> best = new ArrayList<>(kept);
        best.sort(order);
        scoredLast = scored;
        return new Ranked(best, scored);
    }

    private static Comparator<Scored> order(ScoreMode mode) {
        return (a, b) -> {
            if (a.score() != b.score()) {
                return Scoring.better(mode, a.score(), b.score()) ? -1 : 1;
            }
            int c = a.id().compareTo(b.id());
            return c != 0 ? c : Long.compare(a.seq(), b.seq());
        };
    }

    /** How many of an index's answers are re-scored at least: the first max(2·want, this). */
    static final int RESCORE_FLOOR = 64;

    /**
     * A nearest by a vector index (architecture.md §10): its answers, which pass the scan's predicate, its tail, and, in
     * a mode that scores a zero vector, the zero vectors a {@code cosine} or {@code l2_unit} graph holds apart; all
     * checked the same way, each entity and vector read at the snapshot and scored exactly. Null if no index can
     * answer.
     *
     * <p>Reads are kept down. With no predicate, the index's walk reads no rows: a version it holds visible at the
     * snapshot is an entity that exists there, its vector row being an extension of it, and the transaction's own
     * deletes are in the tail. Only the first max(2·want, 64) answers are read and re-scored, which settles ties and near
     * misses of the index's own measure without reading the whole beam.
     */
    private Ranked indexSearch(Physical.Nearest n, Physical.IndexSearch h) {
        Physical.Access a = (Physical.Access) n.input();
        Shape shape = a.scope().get(a.as());
        Map<Id, Map<String, Bound>> passed = new HashMap<>();
        java.util.function.Function<Id, Map<String, Bound>> entity = id -> {
            if (passed.containsKey(id)) {
                return passed.get(id);
            }
            Row row = id.classifier() == a.table().id() ? reads.get(a.table(), id) : null;
            Map<String, Bound> r = row == null ? null : row(a.as(), new Bound(id, shape, row));
            if (r != null && a.residual() != null && !a.residual().holds(bindings(r))) {
                r = null;
            }
            passed.put(id, r);
            return r;
        };
        java.util.function.Predicate<Id> accept = a.residual() == null ? id -> id.classifier() == a.table().id()
                : id -> entity.apply(id) != null;
        dev.vexelray.knowledge.txn.VectorIndexes.Hits hits = reads.vectorSearch(n.vectors(), h.metric(), n.query(),
                h.beam(), accept);
        if (hits == null) {
            return null;
        }
        long rescore = Math.max(RESCORE_FLOOR, h.want() > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : 2 * h.want());
        List<Map<String, Bound>> rows = new ArrayList<>();
        for (Id id : hits.ids().subList(0, (int) Math.min(rescore, hits.ids().size()))) {
            Map<String, Bound> r = entity.apply(id);
            if (r != null) {
                rows.add(r);
            }
        }
        // Zero vectors a cosine or l2_unit graph cannot place: scored too where this mode gives them a score.
        boolean zeroScores = n.mode() == ScoreMode.DOT || n.mode() == ScoreMode.L2;
        for (Id id : zeroScores ? hits.unplaced() : List.<Id>of()) {
            Map<String, Bound> r = entity.apply(id);
            if (r != null) {
                rows.add(r);
            }
        }
        for (Id id : hits.tail()) {
            Map<String, Bound> r = entity.apply(id);
            if (r != null) {
                rows.add(r);
            }
        }
        rows.sort(Comparator.comparing(r -> r.get(a.as()).id()));       // a fixed arrival order for ties
        Ranked r = rank(n, rows.iterator());
        lastTail = hits.tail().size();
        return r;
    }

    /** The last index search's tail size, for the audit line. */
    private int lastTail;

    /**
     * The rows of a nearest's input, a scan, found by the space's vector table: each vector's entity looked up by ID,
     * kept if the scan's predicate holds. Each vector read is cached, so it is not read again to score it.
     */
    private Iterator<Map<String, Bound>> flatSpace(Physical.Nearest n) {
        Physical.Access a = (Physical.Access) n.input();
        Shape shape = a.scope().get(a.as());
        Map<Id, Stored> cache = vectorCache.computeIfAbsent(n.vectors().id(), x -> new HashMap<>());
        List<Map.Entry<Id, Row>> found = reads.scan(n.vectors());
        return flatMap(found.iterator(), e -> {
            cache.put(e.getKey(), stored(n.space(), e.getValue()));
            Row row = reads.get(a.table(), e.getKey());
            if (row == null) {
                return List.of();
            }
            Map<String, Bound> r = row(a.as(), new Bound(e.getKey(), shape, row));
            return a.residual() == null || a.residual().holds(bindings(r)) ? List.of(r) : List.of();
        });
    }

    // ---- grouping ----

    /** One aggregate's running state. */
    private static final class Acc {
        long count;
        Object value;
    }

    private Iterator<Map<String, Bound>> group(Physical.Group g) {
        Shape shape = g.scope().get(g.as());
        Map<List<Object>, Object[]> groups = new LinkedHashMap<>();
        for (Iterator<Map<String, Bound>> it = open(g.input()); it.hasNext(); ) {
            Bindings b = bindings(it.next());
            Object[] keyValues = new Object[g.keyCompiled().size()];
            List<Object> key = new ArrayList<>(keyValues.length);
            for (int i = 0; i < keyValues.length; i++) {
                Compiled c = g.keyCompiled().get(i);
                keyValues[i] = c.eval(b);
                key.add(key(c.type(), c.type(), keyValues[i]));     // null is a key too: nulls group together
            }
            Object[] state = groups.get(key);
            if (state == null) {
                if (groups.size() >= maxRows) {
                    throw new QueryTooLarge("a grouping holds more than " + maxRows + " groups");
                }
                state = new Object[2];
                state[0] = keyValues;
                Acc[] accs = new Acc[g.aggregates().size()];
                for (int i = 0; i < accs.length; i++) {
                    accs[i] = new Acc();
                }
                state[1] = accs;
                groups.put(key, state);
            }
            Acc[] accs = (Acc[]) state[1];
            for (int i = 0; i < accs.length; i++) {
                Rel.Agg a = g.aggregates().get(i);
                Compiled arg = g.args().get(i);
                accumulate(a.fn(), arg == null ? null : arg.type(), accs[i], arg == null ? Boolean.TRUE : arg.eval(b));
            }
        }
        if (groups.isEmpty() && g.keys().isEmpty()) {
            Acc[] accs = new Acc[g.aggregates().size()];
            for (int i = 0; i < accs.length; i++) {
                accs[i] = new Acc();
            }
            groups.put(List.of(), new Object[] {new Object[0], accs});
        }
        List<Map<String, Bound>> out = new ArrayList<>();
        for (Object[] state : groups.values()) {
            Object[] keyValues = (Object[]) state[0];
            Acc[] accs = (Acc[]) state[1];
            List<Object> values = new ArrayList<>(Arrays.asList(keyValues));
            for (int i = 0; i < accs.length; i++) {
                Compiled arg = g.args().get(i);
                values.add(result(g.aggregates().get(i).fn(), arg == null ? null : arg.type(), accs[i]));
            }
            out.add(row(g.as(), new Bound(null, shape, Row.of(values))));
        }
        return out.iterator();
    }

    /** Folds one value into an aggregate; nulls are skipped, except by a count of rows ({@code value} non-null). */
    static void accumulate(Rel.AggFn fn, ColumnType type, Acc acc, Object value) {
        if (value == null) {
            return;
        }
        acc.count++;
        switch (fn) {
            case COUNT -> {
            }
            case SUM, AVG -> {
                if (type == ColumnType.FLOAT8) {
                    acc.value = (acc.value == null ? 0.0 : (Double) acc.value) + ((Number) value).doubleValue();
                } else if (type == ColumnType.DECIMAL || fn == Rel.AggFn.AVG) {
                    BigDecimal v = value instanceof BigDecimal d ? d : BigDecimal.valueOf(((Number) value).longValue());
                    acc.value = acc.value == null ? v : ((BigDecimal) acc.value).add(v);
                } else {
                    try {
                        acc.value = Math.addExact(acc.value == null ? 0L : (Long) acc.value,
                                ((Number) value).longValue());
                    } catch (ArithmeticException e) {
                        throw new EngineException("a sum overflows int8");
                    }
                }
            }
            case MIN -> {
                if (acc.value == null || ValueOrder.compare(type, value, acc.value) < 0) {
                    acc.value = value;
                }
            }
            case MAX -> {
                if (acc.value == null || ValueOrder.compare(type, value, acc.value) > 0) {
                    acc.value = value;
                }
            }
        }
    }

    /** An aggregate's value: a count is never null, the others are null over no values. */
    static Object result(Rel.AggFn fn, ColumnType type, Acc acc) {
        return switch (fn) {
            case COUNT -> acc.count;
            case SUM, MIN, MAX -> acc.value;
            case AVG -> acc.count == 0 ? null : type == ColumnType.FLOAT8 ? (Double) acc.value / acc.count
                    : ((BigDecimal) acc.value).divide(BigDecimal.valueOf(acc.count), MathContext.DECIMAL128);
        };
    }

    // ---- plumbing ----

    private static <A, B> Iterator<B> map(Iterator<A> in, Function<A, B> f) {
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

    private static <A, B> Iterator<B> flatMap(Iterator<A> in, Function<A, List<B>> f) {
        return new Iterator<>() {
            Iterator<B> current = Collections.emptyIterator();

            @Override
            public boolean hasNext() {
                while (!current.hasNext() && in.hasNext()) {
                    current = f.apply(in.next()).iterator();
                }
                return current.hasNext();
            }

            @Override
            public B next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                return current.next();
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
            case Physical.HashJoin j -> {
                fetch(j.left(), rows, fetched, tables);
                fetch(j.right(), rows, fetched, tables);
            }
            case Physical.Follow x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Extension x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Group g -> fetch(g.input(), rows, fetched, tables);
            case Physical.Expand x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Distinct x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Reach x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Nearest x -> fetch(x.input(), rows, fetched, tables);
            case Physical.Access a -> {
            }
        }
    }
}
