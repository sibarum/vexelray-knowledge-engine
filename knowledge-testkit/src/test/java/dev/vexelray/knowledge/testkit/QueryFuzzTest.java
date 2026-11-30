package dev.vexelray.knowledge.testkit;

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
import dev.vexelray.knowledge.expr.ValueOrder;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.4, on single-type queries (T8): random data in a root table and a hierarchical child, random
 * queries from the IR (filters, subtree scans, sorts, limits, projections), each run through the planner with every
 * access path it could choose forced in turn, and through a naive evaluator that scans the table at the same
 * snapshot and evaluates the IR directly. Every result must equal the naive one: in order under a sort (whose keys
 * end with the ID, so the order is total), as a multiset otherwise.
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

    static final String[] NAMES = {"", "a", "ab", "abc", "b", "ba", "é"};
    static final BigDecimal[] AMTS = {BigDecimal.ZERO, new BigDecimal("1.5"), new BigDecimal("1.50"),
            new BigDecimal("-2"), new BigDecimal("10"), new BigDecimal("0.001")};
    static final long[] BIGS = {-1, 0, 1, 5_000_000_000L, Long.MIN_VALUE};

    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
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

    /** A random predicate over {@code def}'s columns as source {@code as}, with constants that often hit. */
    static Expr predicate(TableDef def, String as, Random r, List<Id> accts, int depth) {
        int k = r.nextInt(depth > 0 ? 9 : 5);
        List<String> columns = new ArrayList<>(def.columns().stream().map(c -> c.name()).toList());
        columns.add("id");
        String column = columns.get(r.nextInt(columns.size()));
        ColumnType type = column.equals("id") ? ColumnType.ID : def.columns().get(def.columnIndex(column)).type();
        Expr col = new Expr.Col(r.nextInt(4) == 0 ? "" : as, column);
        Object v = column.equals("id") ? accts.get(r.nextInt(accts.size())) : value(type, r, accts);
        Expr lit = new Expr.Lit(type, r.nextInt(12) == 0 ? null : v);
        return switch (k) {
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
                    : new Expr.In(col, List.of(lit, new Expr.Lit(type, column.equals("id")
                            ? accts.get(r.nextInt(accts.size())) : value(type, r, accts))));
            case 5 -> new Expr.Not(predicate(def, as, r, accts, depth - 1));
            case 6 -> new Expr.Or(List.of(predicate(def, as, r, accts, depth - 1),
                    predicate(def, as, r, accts, depth - 1)));
            default -> new Expr.And(List.of(predicate(def, as, r, accts, depth - 1),
                    predicate(def, as, r, accts, depth - 1)));
        };
    }

    /** A random query, and whether its order is total. */
    record Q(Rel rel, boolean sorted) {
    }

    static Q query(Random r, List<Id> accts) {
        boolean item = r.nextBoolean();
        TableDef def = item ? ITEM : ACCT;
        String as = item ? "i" : "a";
        Rel rel = item && r.nextInt(3) == 0
                ? new Rel.Under("item", as, new Expr.Lit(ColumnType.ID, accts.get(r.nextInt(accts.size()))))
                : new Rel.Scan(def.name(), as);
        for (int f = r.nextInt(3); f > 0; f--) {
            rel = new Rel.Filter(rel, predicate(def, as, r, accts, r.nextBoolean() ? 0 : 2));   // often indexable
        }
        boolean sorted = r.nextBoolean();
        if (sorted) {
            List<Rel.SortKey> keys = new ArrayList<>();
            for (int k = r.nextInt(3); k > 0; k--) {
                keys.add(new Rel.SortKey(new Expr.Col(as, def.columns().get(r.nextInt(def.columns().size())).name()),
                        r.nextBoolean()));
            }
            keys.add(new Rel.SortKey(new Expr.Col(as, "id"), r.nextBoolean()));
            rel = new Rel.Sort(rel, keys);
            if (r.nextBoolean()) {
                rel = new Rel.Limit(rel, r.nextInt(25), r.nextInt(4));
            }
        }
        if (r.nextInt(3) == 0) {
            List<Rel.Named> outputs = new ArrayList<>();
            outputs.add(new Rel.Named("the_id", new Expr.Col(as, "id")));
            String c = def.columns().get(r.nextInt(def.columns().size())).name();
            outputs.add(new Rel.Named("c", new Expr.Col(as, c)));
            outputs.add(new Rel.Named("p", predicate(def, as, r, accts, 1)));
            rel = new Rel.Project(rel, outputs, "out");
        }
        return new Q(rel, sorted);
    }

    // ---- the naive evaluator ----

    /** A row of the naive evaluator: its source's ID (null for a projection) and values. */
    record NRow(Id id, Map<String, Integer> columns, Row row) {
        Object get(String column) {
            Integer i = columns.get(column);
            return i != null ? row.get(i) : column.equals("id") ? id : null;
        }
    }

    static Map<String, Integer> positions(List<String> names) {
        Map<String, Integer> out = new java.util.HashMap<>();
        for (int i = 0; i < names.size(); i++) {
            out.put(names.get(i), i);
        }
        return out;
    }

    /** Evaluates {@code rel} by scanning and filtering, with no planner, at {@code t}'s snapshot. */
    static List<NRow> naive(Rel rel, Txn t, Map<String, Map<String, ColumnType>> types) {
        return switch (rel) {
            case Rel.Scan(String table, String as) -> rows(t.scan(table), table, as, types);
            case Rel.Under(String table, String as, Expr ancestor) ->
                    rows(t.scanUnder(table, (Id) ((Expr.Lit) ancestor).value()), table, as, types);
            case Rel.Filter(Rel input, Expr p) -> {
                Compiled c = Compiler.predicate(p, scope(types));
                yield naive(input, t, types).stream().filter(n -> c.holds(bindings(n))).toList();
            }
            case Rel.Sort(Rel input, List<Rel.SortKey> keys) -> {
                List<NRow> rows = new ArrayList<>(naive(input, t, types));
                List<Compiled> cs = keys.stream().map(k -> Compiler.compile(k.expr(), scope(types))).toList();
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
                yield rows;
            }
            case Rel.Limit(Rel input, long count, long offset) ->
                    naive(input, t, types).stream().skip(offset).limit(count).toList();
            case Rel.Project(Rel input, List<Rel.Named> outputs, String as) -> {
                List<Compiled> cs = outputs.stream().map(o -> Compiler.compile(o.expr(), scope(types))).toList();
                Map<String, Integer> pos = positions(outputs.stream().map(Rel.Named::name).toList());
                List<NRow> out = new ArrayList<>();
                for (NRow n : naive(input, t, types)) {
                    Object[] values = new Object[cs.size()];
                    for (int i = 0; i < values.length; i++) {
                        values[i] = cs.get(i).eval(bindings(n));
                    }
                    out.add(new NRow(null, pos, Row.of(values)));
                }
                yield out;
            }
            default -> throw new IllegalStateException(rel.toString());
        };
    }

    static List<NRow> rows(RowCursor c, String table, String as, Map<String, Map<String, ColumnType>> types) {
        List<String> names = new ArrayList<>(types.get(table).keySet());
        List<NRow> out = new ArrayList<>();
        try (c) {
            while (c.next()) {
                out.add(new NRow(c.id(), positions(names), c.row()));
            }
        }
        return out;
    }

    /** One source in scope at a time, so a column of any source resolves by name. */
    static dev.vexelray.knowledge.expr.Scope scope(Map<String, Map<String, ColumnType>> types) {
        return (source, column) -> {
            for (Map<String, ColumnType> t : types.values()) {
                if (t.containsKey(column)) {
                    return t.get(column);
                }
            }
            if (column.equals("id") || column.equals("the_id")) {
                return ColumnType.ID;
            }
            throw new ExprException("no column " + column);
        };
    }

    static Bindings bindings(NRow n) {
        return (source, column) -> n.get(column);
    }

    // ---- the test ----

    static final Map<String, Map<String, ColumnType>> TYPES;

    static {
        Map<String, Map<String, ColumnType>> m = new java.util.LinkedHashMap<>();
        for (TableDef d : List.of(ACCT, ITEM)) {
            Map<String, ColumnType> cols = new java.util.LinkedHashMap<>();
            d.columns().forEach(c -> cols.put(c.name(), c.type()));
            m.put(d.name(), cols);
        }
        TYPES = m;
    }

    static List<List<Object>> flat(List<NRow> rows) {
        List<List<Object>> out = new ArrayList<>();
        for (NRow n : rows) {
            List<Object> r = new ArrayList<>();
            r.add(n.id());
            for (int i = 0; i < n.row().size(); i++) {
                r.add(n.row().get(i));
            }
            out.add(r);
        }
        return out;
    }

    static List<List<Object>> flat(QueryResult q) {
        List<List<Object>> out = new ArrayList<>();
        for (int k = 0; k < q.rows().size(); k++) {
            List<Object> r = new ArrayList<>();
            r.add(q.ids().isEmpty() ? null : q.ids().get(k));
            for (int i = 0; i < q.rows().get(k).size(); i++) {
                r.add(q.rows().get(k).get(i));
            }
            out.add(r);
        }
        return out;
    }

    static List<String> multiset(List<List<Object>> rows) {
        return rows.stream().map(QueryFuzzTest::show).sorted().toList();
    }

    static String show(List<Object> row) {
        return row.stream().map(v -> v instanceof BigDecimal d ? d.stripTrailingZeros().toPlainString() + "/"
                + d.scale() : String.valueOf(v)).toList().toString();
    }

    @Test
    void everyPlanAgreesWithTheNaiveEvaluator() throws IOException {
        int queries = Integer.getInteger("knowledge.query.fuzz", 2_000);
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        e.ddl(Ddl.createTable(ACCT));
        e.ddl(Ddl.createTable(ITEM));
        Random r = new Random(77);
        List<Id> accts = new ArrayList<>();
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 60; i++) {
                accts.add(t.insert("acct", Row.of(NAMES[r.nextInt(NAMES.length)], maybe(r, r.nextInt(7) - 3),
                        maybe(r, BIGS[r.nextInt(BIGS.length)]), maybe(r, AMTS[r.nextInt(AMTS.length)]),
                        maybe(r, r.nextBoolean()))));
            }
            for (int i = 0; i < 400; i++) {
                t.insert("item", Row.of(accts.get(r.nextInt(accts.size())), maybe(r, NAMES[r.nextInt(NAMES.length)]),
                        maybe(r, r.nextInt(7) - 3), maybe(r, accts.get(r.nextInt(accts.size())))));
            }
        }).committed());
        int forced = 0;
        int indexed = 0;
        for (int n = 0; n < queries; n++) {
            Q q = query(r, accts);
            String text = IrText.print(q.rel());
            List<List<Object>> want;
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                want = flat(naive(q.rel(), t, TYPES));
            }
            int[] candidates = {1};
            for (int k = 0; k < candidates[0]; k++) {
                int choice = k;
                Planner.Chooser chooser = cs -> {
                    candidates[0] = cs.size();
                    return choice;
                };
                List<List<Object>> got;
                String plan;
                try (Txn t = e.begin(TxnOptions.snapshot(), chooser)) {
                    plan = t.explain(q.rel()).toString();
                    got = flat(t.query(q.rel()));
                }
                indexed += plan.contains("by index") || plan.contains("by id") ? 1 : 0;
                forced++;
                if (q.sorted()) {
                    assertEquals(want.stream().map(QueryFuzzTest::show).toList(),
                            got.stream().map(QueryFuzzTest::show).toList(), text + "\n" + plan);
                } else {
                    assertEquals(multiset(want), multiset(got), text + "\n" + plan);
                }
            }
        }
        assertTrue(forced > queries * 6 / 5 && indexed > queries / 4,
                "too little exercised: " + forced + " plans, " + indexed + " by an index or ID");
    }
}
