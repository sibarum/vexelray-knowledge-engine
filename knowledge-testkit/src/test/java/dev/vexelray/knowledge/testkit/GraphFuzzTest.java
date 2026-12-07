package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.expr.ValueOrder;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.QueryFuzzTest.NRel;
import dev.vexelray.knowledge.testkit.QueryFuzzTest.NRow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §8.4: random graphs (sparse to dense) over two node types, one of them hierarchical, with edge tables
 * co-located and not, references, self-loops and cycles; random chains of hops (each direction, inner and left, the
 * edge bound or not, several labels at a step), a reach after them (each direction, depth ranges from 0 and up to
 * the deepest, several labels, the depth bound or not), starting from a scan, a filter or a subtree; then filters,
 * a join, and distinct far nodes, a grouping or a sort and limit over them. The naive reach is breadth first with plain
 * lists. Each query runs through the planner with every adjacency path (and access path) it could choose forced in
 * turn, and through a naive evaluator that builds the adjacency by scanning every edge table and reference column;
 * every result must equal the naive one, as a multiset, or row by row when the order is total.
 */
final class GraphFuzzTest {

    static final TableDef NODE = TableDef.builder("node")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .column("up", ColumnType.ID).references("node", DeleteRule.SET_NULL)
            .index("node_n", "n")
            .build();
    static final TableDef DOC = TableDef.builder("doc")
            .column("owner", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).parent()
            .column("title", ColumnType.TEXT)
            .column("n", ColumnType.INT4)
            .build();
    static final TableDef LINK = TableDef.builder("link")
            .column("a", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).source()
            .column("b", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).target()
            .column("w", ColumnType.INT4)
            .build();
    static final TableDef MATE = TableDef.builder("mate")
            .column("m1", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).parent().source()
            .column("m2", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).target()
            .column("w", ColumnType.INT4)
            .build();
    static final TableDef WROTE = TableDef.builder("wrote")
            .column("who", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).parent().source()
            .column("what", ColumnType.ID).notNull().references("doc", DeleteRule.CASCADE).target()
            .column("y", ColumnType.INT4)
            .build();
    static final TableDef CITE = TableDef.builder("cite")
            .column("x", ColumnType.ID).notNull().references("doc", DeleteRule.CASCADE).source()
            .column("z", ColumnType.ID).notNull().references("doc", DeleteRule.CASCADE).target()
            .build();
    static final List<TableDef> DEFS = List.of(NODE, DOC, LINK, MATE, WROTE, CITE);
    static final GraphDef G = new GraphDef("g", List.of("node", "doc"), List.of(GraphDef.Label.edge("link"),
            GraphDef.Label.edge("mate"), GraphDef.Label.edge("wrote"), GraphDef.Label.edge("cite"),
            GraphDef.Label.reference("node", "up").as("up"), GraphDef.Label.reference("doc", "owner")));

    static final String[] NAMES = {"", "a", "ab", "b", "é"};

    /** The pseudo-table of a reach's depth binding: one int4 column, no ID. */
    static final String DEPTH = "$depth";

    /** Each table's columns with their types. */
    static final Map<String, Map<String, ColumnType>> TABLES = new LinkedHashMap<>();

    static {
        for (TableDef d : DEFS) {
            Map<String, ColumnType> cols = new LinkedHashMap<>();
            d.columns().forEach(c -> cols.put(c.name(), c.type()));
            TABLES.put(d.name(), cols);
        }
        TABLES.put(DEPTH, Map.of("depth", ColumnType.INT4));
    }

    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    // ---- the graph's labels ----

    /** A label as the naive evaluator reads it: its table, and the columns naming its ends (none for a reference's
     *  own row), and the node tables at its ends. */
    record L(String name, String table, String fromColumn, String toColumn, String from, String to) {
        boolean reference() {
            return fromColumn == null;
        }
    }

    static final List<L> LABELS = List.of(
            new L("link", "link", "a", "b", "node", "node"),
            new L("mate", "mate", "m1", "m2", "node", "node"),
            new L("wrote", "wrote", "who", "what", "node", "doc"),
            new L("cite", "cite", "x", "z", "doc", "doc"),
            new L("up", "node", null, "up", "node", "node"),
            new L("doc.owner", "doc", null, "owner", "doc", "node"));

    static L label(String name) {
        return LABELS.stream().filter(l -> l.name().equals(name)).findFirst().orElseThrow();
    }

    // ---- random queries ----

    record Source(String as, String table) {
    }

    /** A query; whether its order is total and so compared row by row; whether it groups (compared by value). */
    record Q(Rel rel, boolean sorted, boolean grouped) {
    }

    static Object value(ColumnType t, Random r, List<Id> ids) {
        return switch (t) {
            case TEXT -> NAMES[r.nextInt(NAMES.length)];
            case INT4 -> r.nextInt(5) - 1;
            case ID -> ids.get(r.nextInt(ids.size()));
            default -> throw new IllegalStateException(t.toString());
        };
    }

    static Expr predicate(List<Source> sources, Random r, List<Id> ids, int depth) {
        Source s = sources.get(r.nextInt(sources.size()));
        List<String> names = new ArrayList<>(TABLES.get(s.table()).keySet());
        if (!s.table().equals(DEPTH)) {
            names.add("id");
        }
        String column = names.get(r.nextInt(names.size()));
        ColumnType type = column.equals("id") ? ColumnType.ID : TABLES.get(s.table()).get(column);
        Expr col = new Expr.Col(s.as(), column);
        Expr lit = new Expr.Lit(type, value(type, r, ids));
        return switch (r.nextInt(depth > 0 ? 6 : 4)) {
            case 0, 1 -> new Expr.Cmp(type == ColumnType.INT4 ? Expr.CmpOp.values()[r.nextInt(6)]
                    : r.nextBoolean() ? Expr.CmpOp.EQ : Expr.CmpOp.NE, col, lit);
            case 2 -> new Expr.IsNull(col);
            case 3 -> new Expr.Not(new Expr.IsNull(col));
            case 4 -> new Expr.Or(List.of(predicate(sources, r, ids, depth - 1), predicate(sources, r, ids, depth - 1)));
            default -> new Expr.And(List.of(predicate(sources, r, ids, depth - 1),
                    predicate(sources, r, ids, depth - 1)));
        };
    }

    /** The labels leading from {@code table} going {@code d}, grouped by the node type they reach. */
    static Map<String, List<String>> groups(String table, Rel.Direction d) {
        Map<String, List<String>> out = new TreeMap<>();
        for (L l : LABELS) {
            if (d != Rel.Direction.IN && l.from().equals(table)) {
                out.computeIfAbsent(l.to(), k -> new ArrayList<>()).add(l.name());
            }
            if (d != Rel.Direction.OUT && l.to().equals(table)) {
                List<String> g = out.computeIfAbsent(l.from(), k -> new ArrayList<>());
                if (!g.contains(l.name())) {
                    g.add(l.name());
                }
            }
        }
        return out;
    }

    static Q query(Random r, List<Id> ids, List<Id> nodes) {
        List<Source> sources = new ArrayList<>();
        String start = r.nextBoolean() ? "node" : "doc";
        sources.add(new Source("s0", start));
        boolean reach = r.nextInt(3) == 0;
        Rel rel = new Rel.Scan(start, "s0");
        if (start.equals("doc") && r.nextInt(4) == 0) {             // a subtree: one node's documents
            rel = new Rel.Under("doc", "s0", new Expr.Lit(ColumnType.ID, nodes.get(r.nextInt(nodes.size()))));
        } else if (r.nextBoolean()) {
            rel = new Rel.Filter(rel, predicate(sources, r, ids, 1));
        } else if (reach) {
            // A reach from every node costs an adjacency read per node reached per start: start from a few.
            rel = new Rel.Filter(rel, new Expr.Cmp(Expr.CmpOp.EQ, new Expr.Col("s0", "n"),
                    new Expr.Lit(ColumnType.INT4, r.nextInt(5) - 1)));
        }
        String at = start;
        for (int step = 1; step <= 1 + r.nextInt(2); step++) {
            Rel.Direction d = Rel.Direction.values()[r.nextInt(3)];
            Map<String, List<String>> gs = groups(at, d);
            List<String> types = new ArrayList<>(gs.keySet());
            String far = types.get(r.nextInt(types.size()));
            List<String> labels = new ArrayList<>(gs.get(far));
            java.util.Collections.shuffle(labels, r);
            labels = labels.subList(0, 1 + r.nextInt(labels.size()));
            String edgeAs = labels.size() == 1 && !label(labels.getFirst()).reference() && r.nextBoolean()
                    ? "e" + step : null;
            String nodeAs = "s" + step;
            rel = new Rel.Expand(rel, "s" + (step - 1), "g", labels, d, edgeAs, nodeAs,
                    r.nextBoolean() ? Rel.JoinKind.INNER : Rel.JoinKind.LEFT);
            if (edgeAs != null) {
                sources.add(new Source(edgeAs, label(labels.getFirst()).table()));
            }
            sources.add(new Source(nodeAs, far));
            at = far;
        }
        if (reach && groups(at, Rel.Direction.BOTH).containsKey(at)) {     // a reach, back to its own type
            Rel.Direction d;
            List<String> back;
            do {
                d = Rel.Direction.values()[r.nextInt(3)];
                back = groups(at, d).get(at);
            } while (back == null);
            List<String> labels = new ArrayList<>(back);
            java.util.Collections.shuffle(labels, r);
            labels = labels.subList(0, 1 + r.nextInt(labels.size()));
            int min = r.nextInt(3);
            int max = r.nextInt(4) == 0 ? Rel.MAX_REACH : min + r.nextInt(4);
            String depthAs = r.nextBoolean() ? "d9" : null;
            rel = new Rel.Reach(rel, sources.getLast().as(), "g", labels, d, min, max, "s9", depthAs);
            if (depthAs != null) {
                sources.add(new Source(depthAs, DEPTH));
            }
            sources.add(new Source("s9", at));
        }
        if (r.nextBoolean()) {
            rel = new Rel.Filter(rel, predicate(sources, r, ids, 2));
        }
        if (r.nextInt(5) == 0) {                                    // slice 2's join, over a traversal
            Source last = sources.getLast();
            boolean toDocs = last.table().equals("node");
            Expr on = toDocs
                    ? new Expr.Cmp(Expr.CmpOp.EQ, new Expr.Col("j", "owner"), new Expr.Col(last.as(), "id"))
                    : new Expr.Cmp(Expr.CmpOp.EQ, new Expr.Col("j", "id"), new Expr.Col(last.as(), "owner"));
            rel = new Rel.Join(r.nextBoolean() ? Rel.JoinKind.INNER : Rel.JoinKind.LEFT, rel,
                    new Rel.Scan(toDocs ? "doc" : "node", "j"), on);
            sources.add(new Source("j", toDocs ? "doc" : "node"));
        }
        switch (r.nextInt(5)) {
            case 0 -> {
                Source last = sources.getLast();
                List<String> cols = new ArrayList<>(TABLES.get(last.table()).keySet());
                rel = new Rel.Distinct(rel, List.of(new Expr.Col(last.as(), "id")));
                rel = new Rel.Project(rel, List.of(new Rel.Named("k", new Expr.Col(last.as(), "id")),
                        new Rel.Named("c", new Expr.Col(last.as(), cols.get(r.nextInt(cols.size()))))), "out");
                return new Q(rel, false, false);
            }
            case 1 -> {
                return new Q(group(rel, sources, r), false, true);
            }
            case 2 -> {
                List<Rel.SortKey> keys = new ArrayList<>();
                for (int k = r.nextInt(3); k > 0; k--) {
                    Source s = sources.get(r.nextInt(sources.size()));
                    List<String> cols = new ArrayList<>(TABLES.get(s.table()).keySet());
                    keys.add(new Rel.SortKey(new Expr.Col(s.as(), cols.get(r.nextInt(cols.size()))), r.nextBoolean()));
                }
                for (Source s : sources) {                          // a total order: rows equal on every ID are equal
                    if (!s.table().equals(DEPTH)) {
                        keys.add(new Rel.SortKey(new Expr.Col(s.as(), "id"), r.nextBoolean()));
                    }
                }
                rel = new Rel.Sort(rel, keys);
                if (r.nextBoolean()) {
                    rel = new Rel.Limit(rel, r.nextInt(25), r.nextInt(4));
                }
                return new Q(rel, true, false);
            }
            default -> {
                return new Q(rel, false, false);
            }
        }
    }

    /** A random grouping over a traversal: keys of any source's columns, a count, and aggregates of int4 and text. */
    static Rel group(Rel rel, List<Source> sources, Random r) {
        List<Rel.Named> keys = new ArrayList<>();
        for (int k = r.nextInt(3); k > 0; k--) {
            Source s = sources.get(r.nextInt(sources.size()));
            List<String> cols = new ArrayList<>(TABLES.get(s.table()).keySet());
            keys.add(new Rel.Named("k" + keys.size(), new Expr.Col(s.as(), cols.get(r.nextInt(cols.size())))));
        }
        List<Rel.Agg> aggs = new ArrayList<>();
        aggs.add(new Rel.Agg("rows", Rel.AggFn.COUNT, null));
        for (int k = 1 + r.nextInt(2); k > 0; k--) {
            Source s = sources.get(r.nextInt(sources.size()));
            List<String> cols = TABLES.get(s.table()).entrySet().stream()
                    .filter(c -> c.getValue() == ColumnType.INT4 || c.getValue() == ColumnType.TEXT)
                    .map(Map.Entry::getKey).toList();
            if (cols.isEmpty()) {
                continue;
            }
            String column = cols.get(r.nextInt(cols.size()));
            Rel.AggFn fn = TABLES.get(s.table()).get(column) == ColumnType.INT4 ? Rel.AggFn.values()[r.nextInt(5)]
                    : List.of(Rel.AggFn.COUNT, Rel.AggFn.MIN, Rel.AggFn.MAX).get(r.nextInt(3));
            aggs.add(new Rel.Agg("g" + aggs.size(), fn, new Expr.Col(s.as(), column)));
        }
        return new Rel.GroupBy(rel, keys, aggs, "g");
    }

    // ---- the naive evaluator ----

    /** Every table's rows, read once at the query's snapshot, and every row by ID. */
    record World(Map<String, List<NRow>> rows, Map<Id, NRow> byId, Map<Id, String> tableOf) {
    }

    static World world(Txn t) {
        Map<String, List<NRow>> rows = new LinkedHashMap<>();
        Map<Id, NRow> byId = new HashMap<>();
        Map<Id, String> tableOf = new HashMap<>();
        for (TableDef def : DEFS) {
            String table = def.name();
            List<String> names = new ArrayList<>(TABLES.get(table).keySet());
            List<NRow> out = new ArrayList<>();
            try (RowCursor c = t.scan(table)) {
                while (c.next()) {
                    Map<String, Object> values = new LinkedHashMap<>();
                    for (int i = 0; i < names.size(); i++) {
                        values.put(names.get(i), c.row().get(i));
                    }
                    NRow n = new NRow(c.id(), values);
                    out.add(n);
                    byId.put(c.id(), n);
                    tableOf.put(c.id(), table);
                }
            }
            rows.put(table, out);
        }
        return new World(rows, byId, tableOf);
    }

    static NRel naive(Rel rel, World w) {
        return switch (rel) {
            case Rel.Scan(String table, String as) -> {
                List<Map<String, NRow>> out = new ArrayList<>();
                for (NRow n : w.rows().get(table)) {
                    Map<String, NRow> m = new LinkedHashMap<>();
                    m.put(as, n);
                    out.add(m);
                }
                yield new NRel(out, Map.of(as, TABLES.get(table)), Map.of(as, true));
            }
            case Rel.Filter(Rel input, Expr p) -> {
                NRel in = naive(input, w);
                Compiled c = Compiler.predicate(p, QueryFuzzTest.scope(in));
                yield new NRel(in.rows().stream().filter(n -> c.holds(QueryFuzzTest.bindings(n))).toList(), in.scope(),
                        in.entity());
            }
            case Rel.Under(String table, String as, Expr ancestor) -> {     // documents: one level under a node
                Id at = (Id) ((Expr.Lit) ancestor).value();
                List<Map<String, NRow>> out = new ArrayList<>();
                for (NRow n : w.rows().get(table)) {
                    if (at.equals(n.get("owner"))) {
                        Map<String, NRow> m = new LinkedHashMap<>();
                        m.put(as, n);
                        out.add(m);
                    }
                }
                yield new NRel(out, Map.of(as, TABLES.get(table)), Map.of(as, true));
            }
            case Rel.Join(Rel.JoinKind kind, Rel left, Rel right, Expr on) -> {
                NRel l = naive(left, w);
                NRel rr = naive(right, w);
                NRel both = new NRel(List.of(), QueryFuzzTest.merge(l.scope(), rr.scope()),
                        QueryFuzzTest.merge(l.entity(), rr.entity()));
                Compiled c = Compiler.predicate(on, QueryFuzzTest.scope(both));
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> a : l.rows()) {
                    boolean matched = false;
                    for (Map<String, NRow> b : rr.rows()) {
                        Map<String, NRow> m = new LinkedHashMap<>(a);
                        m.putAll(b);
                        if (c.holds(QueryFuzzTest.bindings(m))) {
                            out.add(m);
                            matched = true;
                        }
                    }
                    if (!matched && kind == Rel.JoinKind.LEFT) {
                        Map<String, NRow> m = new LinkedHashMap<>(a);
                        rr.scope().keySet().forEach(s -> m.put(s, null));
                        out.add(m);
                    }
                }
                yield new NRel(out, both.scope(), both.entity());
            }
            case Rel.Sort(Rel input, List<Rel.SortKey> keys) -> {
                NRel in = naive(input, w);
                List<Map<String, NRow>> rows = new ArrayList<>(in.rows());
                List<Compiled> cs = keys.stream().map(k -> Compiler.compile(k.expr(), QueryFuzzTest.scope(in))).toList();
                rows.sort((a, b) -> {
                    for (int i = 0; i < keys.size(); i++) {
                        int c = ValueOrder.compare(cs.get(i).type(), cs.get(i).eval(QueryFuzzTest.bindings(a)),
                                cs.get(i).eval(QueryFuzzTest.bindings(b)));
                        if (c != 0) {
                            return keys.get(i).descending() ? -c : c;
                        }
                    }
                    return 0;
                });
                yield new NRel(rows, in.scope(), in.entity());
            }
            case Rel.Limit(Rel input, long count, long offset) -> {
                NRel in = naive(input, w);
                yield new NRel(in.rows().stream().skip(offset).limit(count).toList(), in.scope(), in.entity());
            }
            case Rel.GroupBy(Rel input, List<Rel.Named> keys, List<Rel.Agg> aggs, String as) ->
                    QueryFuzzTest.naiveGroup(naive(input, w), keys, aggs, as);
            case Rel.Expand x -> expand(naive(x.input(), w), x, w);
            case Rel.Reach x -> reach(naive(x.input(), w), x, w);
            case Rel.Distinct(Rel input, List<Expr> keys) -> {
                NRel in = naive(input, w);
                List<Compiled> ks = keys.stream().map(k -> Compiler.compile(k, QueryFuzzTest.scope(in))).toList();
                List<Object[]> seen = new ArrayList<>();
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> m : in.rows()) {
                    Object[] k = new Object[ks.size()];
                    for (int i = 0; i < k.length; i++) {
                        k[i] = ks.get(i).eval(QueryFuzzTest.bindings(m));
                    }
                    boolean dup = false;
                    for (Object[] s : seen) {
                        boolean same = true;
                        for (int i = 0; i < k.length && same; i++) {
                            same = s[i] == null ? k[i] == null : k[i] != null && ValueOrder.equal(ks.get(i).type(), s[i],
                                    k[i]);
                        }
                        dup |= same;
                    }
                    if (!dup) {
                        seen.add(k);
                        out.add(m);
                    }
                }
                yield new NRel(out, in.scope(), in.entity());
            }
            case Rel.Project(Rel input, List<Rel.Named> outputs, String as) -> {
                NRel in = naive(input, w);
                List<Compiled> cs = outputs.stream().map(o -> Compiler.compile(o.expr(), QueryFuzzTest.scope(in)))
                        .toList();
                Map<String, ColumnType> types = new LinkedHashMap<>();
                for (int i = 0; i < outputs.size(); i++) {
                    types.put(outputs.get(i).name(), cs.get(i).type());
                }
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> m : in.rows()) {
                    Map<String, Object> values = new LinkedHashMap<>();
                    for (int i = 0; i < cs.size(); i++) {
                        values.put(outputs.get(i).name(), cs.get(i).eval(QueryFuzzTest.bindings(m)));
                    }
                    out.add(Map.of(as, new NRow(null, values)));
                }
                yield new NRel(out, Map.of(as, types), Map.of(as, false));
            }
            default -> throw new IllegalStateException(rel.toString());
        };
    }

    /**
     * A hop by brute force: for each row, every label's edges at the node found by scanning the label's whole table;
     * going both ways, an edge whose ends are both the node is counted once.
     */
    static NRel expand(NRel in, Rel.Expand x, World w) {
        List<Map<String, NRow>> out = new ArrayList<>();
        String edgeTable = x.edgeAs() == null ? null : label(x.labels().getFirst()).table();
        for (Map<String, NRow> m : in.rows()) {
            NRow b = m.get(x.source());
            List<NRow[]> hops = b == null ? List.of() : hops(b, x.labels(), x.direction(), w);
            for (NRow[] h : hops) {
                Map<String, NRow> r = new LinkedHashMap<>(m);
                if (x.edgeAs() != null) {
                    r.put(x.edgeAs(), h[0]);
                }
                r.put(x.nodeAs(), h[1]);
                out.add(r);
            }
            if (hops.isEmpty() && x.kind() == Rel.JoinKind.LEFT) {
                Map<String, NRow> r = new LinkedHashMap<>(m);
                if (x.edgeAs() != null) {
                    r.put(x.edgeAs(), null);
                }
                r.put(x.nodeAs(), null);
                out.add(r);
            }
        }
        Map<String, Map<String, ColumnType>> scope = new LinkedHashMap<>(in.scope());
        Map<String, Boolean> entity = new LinkedHashMap<>(in.entity());
        if (x.edgeAs() != null) {
            scope.put(x.edgeAs(), TABLES.get(edgeTable));
            entity.put(x.edgeAs(), true);
        }
        scope.put(x.nodeAs(), TABLES.get(farOf(x, in)));
        entity.put(x.nodeAs(), true);
        return new NRel(out, scope, entity);
    }

    /**
     * A reach by brute force: breadth first with a plain list for a frontier and a list of the visited, the edges at
     * each node found by scanning whole tables, as for a hop.
     */
    static NRel reach(NRel in, Rel.Reach x, World w) {
        List<Map<String, NRow>> out = new ArrayList<>();
        Map<Id, List<NRow[]>> memo = new HashMap<>();             // each node's edges, scanned for once
        for (Map<String, NRow> m : in.rows()) {
            NRow start = m.get(x.source());
            if (start == null) {
                continue;
            }
            List<Id> visited = new ArrayList<>(List.of(start.id()));
            List<NRow> frontier = List.of(start);
            if (x.min() == 0) {
                out.add(reached(m, x, start, 0));
            }
            for (int depth = 1; depth <= x.max() && !frontier.isEmpty(); depth++) {
                List<NRow> next = new ArrayList<>();
                for (NRow n : frontier) {
                    for (NRow[] h : memo.computeIfAbsent(n.id(), id -> hops(n, x.labels(), x.direction(), w))) {
                        if (!visited.contains(h[1].id())) {
                            visited.add(h[1].id());
                            next.add(h[1]);
                            if (depth >= x.min()) {
                                out.add(reached(m, x, h[1], depth));
                            }
                        }
                    }
                }
                frontier = next;
            }
        }
        Map<String, Map<String, ColumnType>> scope = new LinkedHashMap<>(in.scope());
        Map<String, Boolean> entity = new LinkedHashMap<>(in.entity());
        scope.put(x.nodeAs(), in.scope().get(x.source()));
        entity.put(x.nodeAs(), true);
        if (x.depthAs() != null) {
            scope.put(x.depthAs(), TABLES.get(DEPTH));
            entity.put(x.depthAs(), false);
        }
        return new NRel(out, scope, entity);
    }

    static Map<String, NRow> reached(Map<String, NRow> m, Rel.Reach x, NRow node, int depth) {
        Map<String, NRow> r = new LinkedHashMap<>(m);
        r.put(x.nodeAs(), node);
        if (x.depthAs() != null) {
            r.put(x.depthAs(), new NRow(null, Map.of("depth", depth)));
        }
        return r;
    }

    /** The edges at node {@code b}, each {edge or null, far node}, found by scanning every label's whole table. */
    static List<NRow[]> hops(NRow b, List<String> labels, Rel.Direction direction, World w) {
        List<NRow[]> hops = new ArrayList<>();
        String table = w.tableOf().get(b.id());
        for (String name : labels) {
            L l = label(name);
            boolean goesOut = direction != Rel.Direction.IN && l.from().equals(table);
            boolean goesIn = direction != Rel.Direction.OUT && l.to().equals(table);
            for (NRow e : w.rows().get(l.table())) {
                Id from = l.reference() ? e.id() : (Id) e.get(l.fromColumn());
                Id to = (Id) e.get(l.toColumn());
                if (to == null) {
                    continue;
                }
                boolean outHere = goesOut && from.equals(b.id());
                boolean inHere = goesIn && to.equals(b.id());
                if (outHere) {
                    hops.add(new NRow[] {l.reference() ? null : e, w.byId().get(to)});
                }
                if (inHere && !outHere) {                           // a self-loop going both ways: once
                    hops.add(new NRow[] {l.reference() ? null : e, w.byId().get(from)});
                }
            }
        }
        return hops;
    }

    /** The node type a hop reaches, from its first label and the source's table (whose columns name it). */
    static String farOf(Rel.Expand x, NRel in) {
        L l = label(x.labels().getFirst());
        String table = TABLES.entrySet().stream().filter(e -> e.getValue().equals(in.scope().get(x.source())))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        return x.direction() != Rel.Direction.IN && l.from().equals(table) ? l.to() : l.from();
    }

    // ---- the test ----

    /** Fills a fresh graph: {@code size} nodes, and documents, edges and references in proportion; returns its IDs,
     *  nodes first. */
    static List<Id> grow(Engine e, Random r, int size, List<Id> nodes) {
        List<Id> docs = new ArrayList<>();
        int loops = 2 + r.nextInt(10);                              // one self-loop in this many edges
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < size; i++) {
                nodes.add(t.insert("node", Row.of(NAMES[r.nextInt(NAMES.length)], QueryFuzzTest.maybe(r, r.nextInt(5) - 1),
                        null)));
            }
            for (Id n : nodes) {                                    // up: none, itself, or another
                Object up = r.nextInt(3) == 0 ? null : r.nextInt(loops) == 0 ? n : nodes.get(r.nextInt(nodes.size()));
                Row row = t.get("node", n).orElseThrow();
                t.update("node", n, Row.of(row.get(0), row.get(1), up));
            }
            for (int i = 0; i < size * 4 / 3; i++) {
                docs.add(t.insert("doc", Row.of(nodes.get(r.nextInt(nodes.size())),
                        QueryFuzzTest.maybe(r, NAMES[r.nextInt(NAMES.length)]), QueryFuzzTest.maybe(r, r.nextInt(5) - 1))));
            }
            for (int i = 0; i < size * (1 + r.nextInt(3)); i++) {   // sparse to dense
                Id a = nodes.get(r.nextInt(nodes.size()));
                Id b = r.nextInt(loops) == 0 ? a : nodes.get(r.nextInt(nodes.size()));
                t.insert("link", Row.of(a, b, QueryFuzzTest.maybe(r, r.nextInt(5) - 1)));
                Id c = nodes.get(r.nextInt(nodes.size()));
                t.insert("mate", Row.of(c, r.nextInt(loops) == 0 ? c : nodes.get(r.nextInt(nodes.size())), r.nextInt(3)));
            }
            for (int i = 0; i < size * 2; i++) {
                t.insert("wrote", Row.of(nodes.get(r.nextInt(nodes.size())), docs.get(r.nextInt(docs.size())),
                        QueryFuzzTest.maybe(r, r.nextInt(5) - 1)));
                Id x = docs.get(r.nextInt(docs.size()));
                t.insert("cite", Row.of(x, r.nextInt(loops) == 0 ? x : docs.get(r.nextInt(docs.size()))));
            }
        }).committed());
        List<Id> ids = new ArrayList<>(nodes);
        ids.addAll(docs);
        return ids;
    }

    static final List<String> SHAPES = List.of("by subtree", "by index", "by column", " out by", " in by", " left",
            "distinct", "reach", "depth 0..", "depth 1..", "link", "mate", "wrote", "cite", "up ", "doc.owner", "under ",
            "join", "group", "sort", "top-k");

    @Test
    void everyTraversalPlanAgreesWithTheNaiveEvaluator() throws IOException {
        int queries = Integer.getInteger("knowledge.graph.fuzz", 1_500);
        int graphs = 3;
        int forced = 0;
        Map<String, Integer> seen = new TreeMap<>();
        for (int g = 0; g < graphs; g++) {
            driver = new LocalDriver();
            Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
            open.add(e);
            DEFS.forEach(d -> e.ddl(Ddl.createTable(d)));
            assertTrue(e.ddl(Ddl.createGraph(G)).committed());
            Random r = new Random(303 + g);
            List<Id> nodes = new ArrayList<>();
            List<Id> ids = grow(e, r, 15 + 10 * g, nodes);
            for (int n = 0; n < queries / graphs; n++) {
                Q q = query(r, ids, nodes);
                String text = IrText.print(q.rel());
                List<List<Object>> want;
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    want = QueryFuzzTest.flat(naive(q.rel(), world(t)));
                }
                int[] candidates = {1};
                for (int k = 0; k < candidates[0]; k++) {
                    int choice = k;
                    Planner.Chooser chooser = cs -> {
                        candidates[0] = Math.max(candidates[0], cs.size());
                        return choice;
                    };
                    List<List<Object>> got;
                    String plan;
                    try (Txn t = Hosts.inProcess(e).begin(TxnOptions.snapshot(), chooser)) {
                        plan = t.explain(q.rel()).toString();
                        QueryResult result = t.query(q.rel());
                        got = QueryFuzzTest.flat(result);
                        assertEquals(result.rows().size(), result.audit().rows(), "the audit counts the rows");
                    }
                    for (String what : SHAPES) {
                        if (plan.contains(what)) {
                            seen.merge(what.strip(), 1, Integer::sum);
                        }
                    }
                    seen.merge(text.contains("both") ? "both" : "one way", 1, Integer::sum);
                    seen.merge(text.matches(".* e[12] .*") ? "edge bound" : "edge unbound", 1, Integer::sum);
                    forced++;
                    if (q.sorted()) {
                        assertEquals(want.stream().map(x -> QueryFuzzTest.show(x, false)).toList(),
                                got.stream().map(x -> QueryFuzzTest.show(x, false)).toList(), text + "\n" + plan);
                    } else {
                        assertEquals(QueryFuzzTest.multiset(want, q.grouped()), QueryFuzzTest.multiset(got, q.grouped()),
                                text + "\n" + plan);
                    }
                }
            }
            e.close();
            open.remove(e);
            if (driver.failure() != null) {
                throw new AssertionError("a step failed", driver.failure());
            }
        }
        assertTrue(forced > queries * 6 / 5, "too few forced plans: " + forced);
        for (String what : SHAPES) {
            assertTrue(seen.getOrDefault(what.strip(), 0) > queries / 60, "too few plans with " + what.strip() + ": " + seen);
        }
        for (String what : List.of("both", "edge bound")) {
            assertTrue(seen.getOrDefault(what, 0) > queries / 40, "too few plans with " + what + ": " + seen);
        }
    }
}
