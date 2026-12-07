package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.expr.Bindings;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.expr.Scope;
import dev.vexelray.knowledge.expr.ValueOrder;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.4: random data in a root table, a hierarchical child and an extension, and random queries from the
 * IR: filters, subtree scans, sorts, limits and projections over one type, and joins (inner and left, on IDs and on
 * numbers of different types), follows, {@code with} and {@code without}, and groupings with every aggregate. Each runs
 * through the planner with every access path it could choose forced in turn, and through a naive evaluator that scans
 * every table at the same snapshot and evaluates the IR directly: nested loops for joins, a linear search for groups.
 * Every result must equal the naive one: in order under a sort (whose keys end with every source's ID, so the order
 * is total), as a multiset otherwise.
 */
final class QueryFuzzTest {

    static final TableDef ACCT = TableDef.builder("acct")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .column("big", ColumnType.INT8)
            .column("amt", ColumnType.DECIMAL)
            .column("ok", ColumnType.BOOL)
            .index("acct_n", "n")
            .index("acct_name_n", "name", "n")
            .index("acct_big", "big")
            .index("acct_amt", "amt")
            .build();

    static final TableDef ITEM = TableDef.builder("item")
            .column("acct", ColumnType.ID).notNull().references("acct", DeleteRule.CASCADE).parent()
            .column("label", ColumnType.TEXT)
            .column("q", ColumnType.INT4)
            .column("other", ColumnType.ID).references("acct", DeleteRule.SET_NULL)
            .index("item_q", "q")
            .index("item_label_q", "label", "q")
            .build();

    static final TableDef FLAG = TableDef.builder("flag")
            .column("why", ColumnType.TEXT)
            .column("w", ColumnType.INT4)
            .index("flag_w", "w")
            .extensionOf("acct")
            .build();

    static final String[] NAMES = {"", "a", "ab", "abc", "b", "ba", "é"};
    static final BigDecimal[] AMTS = {BigDecimal.ZERO, new BigDecimal("1.5"), new BigDecimal("1.50"),
            new BigDecimal("-2"), new BigDecimal("10"), new BigDecimal("0.001")};
    static final long[] BIGS = {-1, 0, 1, 3, 5_000_000_000L};

    /** Each table's columns with their types. */
    static final Map<String, Map<String, ColumnType>> TABLES = new LinkedHashMap<>();

    static {
        for (TableDef d : List.of(ACCT, ITEM, FLAG)) {
            Map<String, ColumnType> cols = new LinkedHashMap<>();
            d.columns().forEach(c -> cols.put(c.name(), c.type()));
            TABLES.put(d.name(), cols);
        }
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

    static <T> T maybe(Random r, T value) {
        return r.nextInt(6) == 0 ? null : value;
    }

    static Object value(ColumnType t, Random r, List<Id> accts) {
        return switch (t) {
            case TEXT -> NAMES[r.nextInt(NAMES.length)];
            case INT4 -> r.nextInt(7) - 3;
            case INT8 -> BIGS[r.nextInt(BIGS.length)];
            case DECIMAL -> AMTS[r.nextInt(AMTS.length)];
            case BOOL -> r.nextBoolean();
            case ID -> accts.get(r.nextInt(accts.size()));
            default -> throw new IllegalStateException(t.toString());
        };
    }

    // ---- random queries ----

    /** A source of a query: its name and table. */
    record Source(String as, String table) {
    }

    /** A random predicate over the sources' columns, with constants that often hit. */
    static Expr predicate(List<Source> sources, Random r, List<Id> accts, int depth) {
        Source s = sources.get(r.nextInt(sources.size()));
        Map<String, ColumnType> cols = TABLES.get(s.table());
        List<String> names = new ArrayList<>(cols.keySet());
        names.add("id");
        String column = names.get(r.nextInt(names.size()));
        ColumnType type = column.equals("id") ? ColumnType.ID : cols.get(column);
        Expr col = new Expr.Col(sources.size() == 1 && r.nextInt(4) == 0 ? "" : s.as(), column);
        Object v = value(type, r, accts);
        Expr lit = new Expr.Lit(type, r.nextInt(12) == 0 ? null : v);
        return switch (r.nextInt(depth > 0 ? 9 : 5)) {
            case 0, 1, 2 -> {
                Expr.CmpOp op = Expr.CmpOp.values()[r.nextInt(6)];
                if (type == ColumnType.BOOL || type == ColumnType.ID) {
                    op = r.nextBoolean() ? Expr.CmpOp.EQ : Expr.CmpOp.NE;
                }
                yield r.nextBoolean() ? new Expr.Cmp(op, col, lit) : new Expr.Cmp(op, lit, col);
            }
            case 3 -> new Expr.IsNull(col);
            case 4 -> type == ColumnType.TEXT
                    ? new Expr.StartsWith(col, new Expr.Lit(ColumnType.TEXT, NAMES[r.nextInt(NAMES.length)]))
                    : new Expr.In(col, List.of(lit, new Expr.Lit(type, value(type, r, accts))));
            case 5 -> new Expr.Not(predicate(sources, r, accts, depth - 1));
            case 6 -> new Expr.Or(List.of(predicate(sources, r, accts, depth - 1),
                    predicate(sources, r, accts, depth - 1)));
            default -> new Expr.And(List.of(predicate(sources, r, accts, depth - 1),
                    predicate(sources, r, accts, depth - 1)));
        };
    }

    /**
     * A random query, whether its order is total, and whether it groups. Equal decimals of different scales (1.5 and
     * 1.50) fall into one group, and tie for min and max: which one a grouping keeps depends on the order rows come
     * in, so a grouped result is compared by value, without scale.
     */
    record Q(Rel rel, boolean sorted, boolean grouped) {
    }

    /** A base of one type, filtered. */
    static Rel base(String table, String as, Random r, List<Id> accts) {
        Rel rel = table.equals("item") && r.nextInt(3) == 0
                ? new Rel.Under("item", as, new Expr.Lit(ColumnType.ID, accts.get(r.nextInt(accts.size()))))
                : new Rel.Scan(table, as);
        for (int f = r.nextInt(3); f > 0; f--) {
            rel = new Rel.Filter(rel, predicate(List.of(new Source(as, table)), r, accts, r.nextBoolean() ? 0 : 2));
        }
        return rel;
    }

    static Q query(Random r, List<Id> accts) {
        List<Source> sources = new ArrayList<>();
        Rel rel;
        switch (r.nextInt(6)) {
            case 0, 1 -> {                                          // one type
                boolean item = r.nextBoolean();
                Source s = new Source(item ? "i" : "a", item ? "item" : "acct");
                sources.add(s);
                rel = base(s.table(), s.as(), r, accts);
            }
            case 2 -> {                                             // a join
                Rel.JoinKind kind = r.nextBoolean() ? Rel.JoinKind.INNER : Rel.JoinKind.LEFT;
                sources.add(new Source("i", "item"));
                sources.add(new Source("a", "acct"));
                Expr on = switch (r.nextInt(4)) {
                    case 0 -> IrText.parseExpr("(= i.acct a.id)");
                    case 1 -> IrText.parseExpr("(= a.id i.other)");
                    case 2 -> IrText.parseExpr("(= i.q a.n)");
                    default -> IrText.parseExpr("(= i.q a.big)");               // int4 against int8
                };
                if (r.nextInt(3) == 0) {
                    on = new Expr.And(List.of(on, predicate(sources, r, accts, 0)));   // a residual
                }
                rel = new Rel.Join(kind, base("item", "i", r, accts), base("acct", "a", r, accts), on);
            }
            case 3 -> {                                             // a follow
                sources.add(new Source("i", "item"));
                sources.add(new Source("a", "acct"));
                rel = new Rel.Follow(base("item", "i", r, accts), "i", r.nextBoolean() ? "other" : "acct", "a",
                        r.nextBoolean() ? Rel.JoinKind.INNER : Rel.JoinKind.LEFT);
            }
            default -> {                                            // with or without the extension
                sources.add(new Source("a", "acct"));
                rel = base("acct", "a", r, accts);
                if (r.nextBoolean()) {
                    sources.add(new Source("f", "flag"));
                    rel = new Rel.With(rel, "a", "flag", "f");
                } else {
                    rel = new Rel.Without(rel, "a", "flag");
                }
            }
        }
        if (sources.size() > 1 && r.nextBoolean()) {
            rel = new Rel.Filter(rel, predicate(sources, r, accts, 2));
        }
        if (r.nextInt(4) == 0) {
            return new Q(group(rel, sources, r), false, true);
        }
        boolean sorted = r.nextBoolean();
        if (sorted) {
            List<Rel.SortKey> keys = new ArrayList<>();
            for (int k = r.nextInt(3); k > 0; k--) {
                Source s = sources.get(r.nextInt(sources.size()));
                List<String> cols = new ArrayList<>(TABLES.get(s.table()).keySet());
                keys.add(new Rel.SortKey(new Expr.Col(s.as(), cols.get(r.nextInt(cols.size()))), r.nextBoolean()));
            }
            for (Source s : sources) {
                keys.add(new Rel.SortKey(new Expr.Col(s.as(), "id"), r.nextBoolean()));
            }
            rel = new Rel.Sort(rel, keys);
            if (r.nextBoolean()) {
                rel = new Rel.Limit(rel, r.nextInt(25), r.nextInt(4));
            }
        }
        if (r.nextInt(4) == 0) {
            Source s = sources.getFirst();
            List<String> cols = new ArrayList<>(TABLES.get(s.table()).keySet());
            rel = new Rel.Project(rel, List.of(new Rel.Named("the_id", new Expr.Col(s.as(), "id")),
                    new Rel.Named("c", new Expr.Col(s.as(), cols.get(r.nextInt(cols.size())))),
                    new Rel.Named("p", predicate(sources, r, accts, 1))), "out");
        }
        return new Q(rel, sorted, false);
    }

    /** A random grouping of {@code rel}: keys of its columns, and aggregates of each kind. */
    static Rel group(Rel rel, List<Source> sources, Random r) {
        List<Rel.Named> keys = new ArrayList<>();
        for (int k = r.nextInt(3); k > 0; k--) {
            Source s = sources.get(r.nextInt(sources.size()));
            List<String> cols = new ArrayList<>(TABLES.get(s.table()).keySet());
            keys.add(new Rel.Named("k" + keys.size(), new Expr.Col(s.as(), cols.get(r.nextInt(cols.size())))));
        }
        List<Rel.Agg> aggs = new ArrayList<>();
        Source s = sources.getFirst();
        boolean acct = s.table().equals("acct");
        aggs.add(new Rel.Agg("rows", Rel.AggFn.COUNT, null));
        for (int k = 1 + r.nextInt(3); k > 0; k--) {
            Rel.AggFn fn = Rel.AggFn.values()[r.nextInt(5)];
            String column = switch (fn) {
                case COUNT, MIN, MAX -> acct ? List.of("name", "n", "big", "amt").get(r.nextInt(4))
                        : List.of("label", "q").get(r.nextInt(2));
                case SUM, AVG -> acct ? List.of("n", "big", "amt").get(r.nextInt(3)) : "q";
            };
            aggs.add(new Rel.Agg("g" + aggs.size(), fn, new Expr.Col(s.as(), column)));
        }
        return new Rel.GroupBy(rel, keys, aggs, "g");
    }

    // ---- the naive evaluator ----

    /** A source's row: its ID (null for a projection) and its columns by name. */
    record NRow(Id id, Map<String, Object> values) {
        Object get(String column) {
            return values.containsKey(column) ? values.get(column) : column.equals("id") ? id : null;
        }
    }

    /** Rows of named sources, each possibly null; the sources' column types in order; whether each has IDs. */
    record NRel(List<Map<String, NRow>> rows, Map<String, Map<String, ColumnType>> scope, Map<String, Boolean> entity) {
    }

    static NRel naive(Rel rel, Txn t) {
        return switch (rel) {
            case Rel.Scan(String table, String as) -> source(rows(t.scan(table), table), table, as);
            case Rel.Under(String table, String as, Expr ancestor) ->
                    source(rows(t.scanUnder(table, (Id) ((Expr.Lit) ancestor).value()), table), table, as);
            case Rel.Filter(Rel input, Expr p) -> {
                NRel in = naive(input, t);
                Compiled c = Compiler.predicate(p, scope(in));
                yield new NRel(in.rows().stream().filter(n -> c.holds(bindings(n))).toList(), in.scope(), in.entity());
            }
            case Rel.Join(Rel.JoinKind kind, Rel left, Rel right, Expr on) -> {
                NRel l = naive(left, t);
                NRel rr = naive(right, t);
                NRel both = new NRel(List.of(), merge(l.scope(), rr.scope()), merge(l.entity(), rr.entity()));
                Compiled c = Compiler.predicate(on, scope(both));
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> a : l.rows()) {
                    boolean matched = false;
                    for (Map<String, NRow> b : rr.rows()) {
                        Map<String, NRow> m = new LinkedHashMap<>(a);
                        m.putAll(b);
                        if (c.holds(bindings(m))) {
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
            case Rel.Follow(Rel input, String source, String reference, String as, Rel.JoinKind kind) -> {
                NRel in = naive(input, t);
                Map<Id, NRow> targets = byId(rows(t.scan("acct"), "acct"));
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> m : in.rows()) {
                    NRow target = m.get(source).get(reference) instanceof Id id ? targets.get(id) : null;
                    if (target != null || kind == Rel.JoinKind.LEFT) {
                        Map<String, NRow> x = new LinkedHashMap<>(m);
                        x.put(as, target);
                        out.add(x);
                    }
                }
                yield new NRel(out, merge(in.scope(), Map.of(as, TABLES.get("acct"))),
                        merge(in.entity(), Map.of(as, true)));
            }
            case Rel.With(Rel input, String source, String extension, String as) -> {
                NRel in = naive(input, t);
                Map<Id, NRow> ext = byId(rows(t.scan(extension), extension));
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> m : in.rows()) {
                    NRow x = ext.get(m.get(source).id());
                    if (x != null) {
                        Map<String, NRow> y = new LinkedHashMap<>(m);
                        y.put(as, x);
                        out.add(y);
                    }
                }
                yield new NRel(out, merge(in.scope(), Map.of(as, TABLES.get(extension))),
                        merge(in.entity(), Map.of(as, true)));
            }
            case Rel.Without(Rel input, String source, String extension) -> {
                NRel in = naive(input, t);
                Map<Id, NRow> ext = byId(rows(t.scan(extension), extension));
                yield new NRel(in.rows().stream().filter(m -> !ext.containsKey(m.get(source).id())).toList(),
                        in.scope(), in.entity());
            }
            case Rel.Sort(Rel input, List<Rel.SortKey> keys) -> {
                NRel in = naive(input, t);
                List<Map<String, NRow>> rows = new ArrayList<>(in.rows());
                List<Compiled> cs = keys.stream().map(k -> Compiler.compile(k.expr(), scope(in))).toList();
                rows.sort((a, b) -> {
                    for (int i = 0; i < keys.size(); i++) {
                        int c = ValueOrder.compare(cs.get(i).type(), cs.get(i).eval(bindings(a)),
                                cs.get(i).eval(bindings(b)));
                        if (c != 0) {
                            return keys.get(i).descending() ? -c : c;
                        }
                    }
                    return 0;
                });
                yield new NRel(rows, in.scope(), in.entity());
            }
            case Rel.Limit(Rel input, long count, long offset) -> {
                NRel in = naive(input, t);
                yield new NRel(in.rows().stream().skip(offset).limit(count).toList(), in.scope(), in.entity());
            }
            case Rel.Project(Rel input, List<Rel.Named> outputs, String as) -> {
                NRel in = naive(input, t);
                List<Compiled> cs = outputs.stream().map(o -> Compiler.compile(o.expr(), scope(in))).toList();
                Map<String, ColumnType> types = new LinkedHashMap<>();
                for (int i = 0; i < outputs.size(); i++) {
                    types.put(outputs.get(i).name(), cs.get(i).type());
                }
                List<Map<String, NRow>> out = new ArrayList<>();
                for (Map<String, NRow> m : in.rows()) {
                    Map<String, Object> values = new LinkedHashMap<>();
                    for (int i = 0; i < cs.size(); i++) {
                        values.put(outputs.get(i).name(), cs.get(i).eval(bindings(m)));
                    }
                    out.add(Map.of(as, new NRow(null, values)));
                }
                yield new NRel(out, Map.of(as, types), Map.of(as, false));
            }
            case Rel.GroupBy(Rel input, List<Rel.Named> keys, List<Rel.Agg> aggs, String as) ->
                    naiveGroup(naive(input, t), keys, aggs, as);
            default -> throw new IllegalStateException(rel.toString());
        };
    }

    /** Groups by comparing every key with {@code =}'s value equality, nulls equal, by linear search. */
    static NRel naiveGroup(NRel in, List<Rel.Named> keys, List<Rel.Agg> aggs, String as) {
        List<Compiled> ks = keys.stream().map(k -> Compiler.compile(k.expr(), scope(in))).toList();
        List<Compiled> args = aggs.stream().map(a -> a.arg() == null ? null : Compiler.compile(a.arg(), scope(in)))
                .toList();
        List<Object[]> groupKeys = new ArrayList<>();
        List<List<Map<String, NRow>>> members = new ArrayList<>();
        for (Map<String, NRow> m : in.rows()) {
            Object[] k = new Object[ks.size()];
            for (int i = 0; i < k.length; i++) {
                k[i] = ks.get(i).eval(bindings(m));
            }
            int found = -1;
            for (int g = 0; g < groupKeys.size() && found < 0; g++) {
                boolean same = true;
                for (int i = 0; i < k.length && same; i++) {
                    Object a = groupKeys.get(g)[i];
                    same = a == null ? k[i] == null : k[i] != null && ValueOrder.equal(ks.get(i).type(), a, k[i]);
                }
                found = same ? g : -1;
            }
            if (found < 0) {
                groupKeys.add(k);
                members.add(new ArrayList<>());
                found = groupKeys.size() - 1;
            }
            members.get(found).add(m);
        }
        if (groupKeys.isEmpty() && keys.isEmpty()) {
            groupKeys.add(new Object[0]);
            members.add(List.of());
        }
        Map<String, ColumnType> types = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            types.put(keys.get(i).name(), ks.get(i).type());
        }
        for (Rel.Agg a : aggs) {
            types.put(a.name(), ColumnType.INT8);      // only the names matter: nothing reads a grouping's types here
        }
        List<Map<String, NRow>> out = new ArrayList<>();
        for (int g = 0; g < groupKeys.size(); g++) {
            Map<String, Object> values = new LinkedHashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                values.put(keys.get(i).name(), groupKeys.get(g)[i]);
            }
            for (int a = 0; a < aggs.size(); a++) {
                Compiled arg = args.get(a);
                List<Object> vs = new ArrayList<>();
                for (Map<String, NRow> m : members.get(g)) {
                    Object v = arg == null ? Boolean.TRUE : arg.eval(bindings(m));
                    if (v != null) {
                        vs.add(v);
                    }
                }
                values.put(aggs.get(a).name(), aggregate(aggs.get(a).fn(), arg == null ? null : arg.type(), vs));
            }
            out.add(Map.of(as, new NRow(null, values)));
        }
        return new NRel(out, Map.of(as, types), Map.of(as, false));
    }

    static Object aggregate(Rel.AggFn fn, ColumnType type, List<Object> vs) {
        if (fn == Rel.AggFn.COUNT) {
            return (long) vs.size();
        }
        if (vs.isEmpty()) {
            return null;
        }
        if (fn == Rel.AggFn.MIN || fn == Rel.AggFn.MAX) {
            Object best = vs.getFirst();
            for (Object v : vs) {
                int c = ValueOrder.compare(type, v, best);
                if (fn == Rel.AggFn.MIN ? c < 0 : c > 0) {
                    best = v;
                }
            }
            return best;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (Object v : vs) {
            sum = sum.add(v instanceof BigDecimal d ? d : BigDecimal.valueOf(((Number) v).longValue()));
        }
        if (fn == Rel.AggFn.AVG) {
            return sum.divide(BigDecimal.valueOf(vs.size()), MathContext.DECIMAL128);
        }
        return type == ColumnType.DECIMAL ? sum : (Object) sum.longValueExact();
    }

    static NRel source(List<NRow> rows, String table, String as) {
        List<Map<String, NRow>> out = new ArrayList<>();
        for (NRow n : rows) {
            Map<String, NRow> m = new LinkedHashMap<>();
            m.put(as, n);
            out.add(m);
        }
        return new NRel(out, Map.of(as, TABLES.get(table)), Map.of(as, true));
    }

    static <V> Map<String, V> merge(Map<String, V> a, Map<String, V> b) {
        Map<String, V> out = new LinkedHashMap<>(a);
        out.putAll(b);
        return out;
    }

    static List<NRow> rows(RowCursor c, String table) {
        List<String> names = new ArrayList<>(TABLES.get(table).keySet());
        List<NRow> out = new ArrayList<>();
        try (c) {
            while (c.next()) {
                Map<String, Object> values = new LinkedHashMap<>();
                for (int i = 0; i < names.size(); i++) {
                    values.put(names.get(i), c.row().get(i));
                }
                out.add(new NRow(c.id(), values));
            }
        }
        return out;
    }

    static Map<Id, NRow> byId(List<NRow> rows) {
        Map<Id, NRow> out = new HashMap<>();
        rows.forEach(n -> out.put(n.id(), n));
        return out;
    }

    static Scope scope(NRel in) {
        return (source, column) -> {
            String s = source.isEmpty() && in.scope().size() == 1 ? in.scope().keySet().iterator().next() : source;
            Map<String, ColumnType> cols = in.scope().get(s);
            if (cols != null && cols.containsKey(column)) {
                return cols.get(column);
            }
            if (cols != null && column.equals("id") && in.entity().get(s)) {
                return ColumnType.ID;
            }
            throw new ExprException("no column " + source + "." + column);
        };
    }

    static Bindings bindings(Map<String, NRow> m) {
        return (source, column) -> {
            NRow n = source.isEmpty() && m.size() == 1 ? m.values().iterator().next() : m.get(source);
            return n == null ? null : n.get(column);
        };
    }

    /** The naive result laid out as the engine lays out a {@link QueryResult}: IDs first for entity sources. */
    static List<List<Object>> flat(NRel n) {
        List<List<Object>> out = new ArrayList<>();
        for (Map<String, NRow> m : n.rows()) {
            List<Object> r = new ArrayList<>();
            for (Map.Entry<String, Map<String, ColumnType>> e : n.scope().entrySet()) {
                NRow row = m.get(e.getKey());
                if (n.entity().get(e.getKey())) {
                    r.add(row == null ? null : row.id());
                }
                for (String c : e.getValue().keySet()) {
                    r.add(row == null ? null : row.values().get(c));
                }
            }
            out.add(r);
        }
        return out;
    }

    static List<List<Object>> flat(QueryResult q) {
        List<List<Object>> out = new ArrayList<>();
        for (int k = 0; k < q.rows().size(); k++) {
            List<Object> r = new ArrayList<>();
            if (!q.ids().isEmpty()) {
                r.add(q.ids().get(k));
            }
            for (int i = 0; i < q.rows().get(k).size(); i++) {
                r.add(q.rows().get(k).get(i));
            }
            out.add(r);
        }
        return out;
    }

    static List<String> multiset(List<List<Object>> rows, boolean byValue) {
        return rows.stream().map(r -> show(r, byValue)).sorted().toList();
    }

    /** A row as text; a decimal with its scale, unless {@code byValue}. */
    static String show(List<Object> row, boolean byValue) {
        return row.stream().map(v -> v instanceof BigDecimal d ? d.stripTrailingZeros().toPlainString()
                + (byValue ? "" : "/" + d.scale()) : String.valueOf(v)).toList().toString();
    }

    // ---- the test ----

    @Test
    void everyPlanAgreesWithTheNaiveEvaluator() throws IOException {
        int queries = Integer.getInteger("knowledge.query.fuzz", 2_000);
        driver = new LocalDriver();
        Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        e.ddl(Ddl.createTable(ACCT));
        e.ddl(Ddl.createTable(ITEM));
        e.ddl(Ddl.createTable(FLAG));
        Random r = new Random(77);
        List<Id> accts = new ArrayList<>();
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 60; i++) {
                Id a = t.insert("acct", Row.of(NAMES[r.nextInt(NAMES.length)], maybe(r, r.nextInt(7) - 3),
                        maybe(r, BIGS[r.nextInt(BIGS.length)]), maybe(r, AMTS[r.nextInt(AMTS.length)]),
                        maybe(r, r.nextBoolean())));
                accts.add(a);
                if (r.nextBoolean()) {
                    t.update("flag", a, Row.of(maybe(r, NAMES[r.nextInt(NAMES.length)]), maybe(r, r.nextInt(4))));
                }
            }
            for (int i = 0; i < 400; i++) {
                t.insert("item", Row.of(accts.get(r.nextInt(accts.size())), maybe(r, NAMES[r.nextInt(NAMES.length)]),
                        maybe(r, r.nextInt(7) - 3), maybe(r, accts.get(r.nextInt(accts.size())))));
            }
        }).committed());
        int forced = 0;
        int indexed = 0;
        Map<String, Integer> kinds = new java.util.TreeMap<>();
        for (int n = 0; n < queries; n++) {
            Q q = query(r, accts);
            String text = IrText.print(q.rel());
            List<List<Object>> want;
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                want = flat(naive(q.rel(), t));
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
                    got = flat(result);
                    assertEquals(result.rows().size(), result.audit().rows(), "the audit counts the rows");
                }
                for (String op : List.of("hash-join", "follow", "with", "without", "group", "top-k", "by index")) {
                    if (plan.contains(op)) {
                        kinds.merge(op, 1, Integer::sum);
                    }
                }
                indexed += plan.contains("by index") || plan.contains("by id") ? 1 : 0;
                forced++;
                if (q.sorted()) {
                    assertEquals(want.stream().map(x -> show(x, false)).toList(),
                            got.stream().map(x -> show(x, false)).toList(), text + "\n" + plan);
                } else {
                    assertEquals(multiset(want, q.grouped()), multiset(got, q.grouped()), text + "\n" + plan);
                }
            }
        }
        assertTrue(forced > queries * 6 / 5 && indexed > queries / 4,
                "too little exercised: " + forced + " plans, " + indexed + " by an index or ID");
        for (String op : List.of("hash-join", "follow", "with", "without", "group", "top-k")) {
            assertTrue(kinds.getOrDefault(op, 0) > queries / 50, "too few plans with " + op + ": " + kinds);
        }
    }
}
