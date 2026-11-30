package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.EvalException;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.expr.Scope;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.txn.Catalog;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The analyser and planner (slice 2 plan §7.9), in one pass over a query's plan IR. Analysing resolves every name
 * against the catalog at the query's snapshot and types every expression, refusing what does not; it trusts nothing
 * the client built. Planning pushes the filters directly over a scan down into it and gives each scan an access path:
 * the table scan, an ID lookup, the subtree range of an {@code under}, or the public index whose {@code cost()} is
 * lowest for the pushed predicate. A sort under a limit becomes a top-k.
 *
 * <p>The pushed predicate is always applied whole to the rows a path reads, so a path need only cover the rows it
 * wants, and every path gives the same rows: the fuzzer forces each one ({@link Chooser}) and compares.
 *
 * <p>Single-type queries only, so far (slice 2's T8): joins, {@code Follow}, {@code With}, {@code Without} and grouping
 * are refused until T9.
 */
public final class Planner {

    /** Which of a scan's candidate paths to read by: by default the cheapest, the first of equals. */
    @FunctionalInterface
    public interface Chooser {

        /** The position in {@code candidates} to use. */
        int choose(List<Physical.Candidate> candidates);

        Chooser CHEAPEST = candidates -> {
            int best = 0;
            for (int i = 1; i < candidates.size(); i++) {
                if (candidates.get(i).cost() < candidates.get(best).cost()) {
                    best = i;
                }
            }
            return best;
        };
    }

    /** What a table scan costs: as much as reading a whole index. */
    static final long TABLE_SCAN = 1_000;
    /** What a subtree range costs. */
    static final long UNDER = 100;
    /** What an ID lookup costs. */
    static final long BY_ID = 1;

    private final Catalog.Schema schema;
    private final Function<Catalog.Table, List<SecondaryIndex>> indexes;
    private final Chooser chooser;

    private Planner(Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes, Chooser chooser) {
        this.schema = schema;
        this.indexes = indexes;
        this.chooser = chooser;
    }

    /**
     * The physical plan for {@code query} against {@code schema}.
     *
     * @param indexes each table's indexes, in {@code allIndexes} order
     * @throws EngineException if it does not analyse
     */
    public static Physical plan(Rel query, Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes,
                                Chooser chooser) {
        Planner p = new Planner(schema, indexes, chooser);
        Physical plan = p.build(query);
        p.checkFetches(plan, plan.scope());
        return plan;
    }

    // ---- analysis and planning ----

    private Physical build(Rel rel) {
        return switch (rel) {
            case Rel.Scan(String type, String as) -> access(entityTable(type), as, null, null);
            case Rel.Under(String type, String as, Expr ancestor) -> under(type, as, ancestor);
            case Rel.Filter(Rel input, Expr predicate) -> filter(build(input), predicate);
            case Rel.Project(Rel input, List<Rel.Named> outputs, String as) -> project(build(input), outputs, as);
            case Rel.Sort(Rel input, List<Rel.SortKey> keys) -> sort(build(input), keys);
            case Rel.Limit(Rel input, long count, long offset) -> limit(build(input), count, offset);
            case Rel.Fetch(Rel input, List<Rel.FetchPath> paths) -> fetch(build(input), paths);
            case Rel.Join j -> unsupported("a join");
            case Rel.Follow f -> unsupported("follow");
            case Rel.With w -> unsupported("with");
            case Rel.Without w -> unsupported("without");
            case Rel.GroupBy g -> unsupported("group");
        };
    }

    private static Physical unsupported(String what) {
        throw new EngineException(what + " is not supported yet: single-type queries only (slice 2, T9 adds it)");
    }

    private Catalog.Table entityTable(String name) {
        Catalog.Table t = schema.table(name).orElseThrow(() -> new EngineException("no table " + name));
        if (t.def().extensionOf() != null) {
            throw new EngineException(name + " is an extension of " + t.def().extensionOf()
                    + "; query its base with it");
        }
        return t;
    }

    private Physical under(String type, String as, Expr ancestor) {
        Catalog.Table t = entityTable(type);
        Compiled c = compile(ancestor, Map.of());
        if (c.type() != ColumnType.ID) {
            throw new EngineException("an under ancestor is an ID, not " + c.type() + ": " + IrText.print(ancestor));
        }
        Id id = (Id) constant(c);
        if (id != null) {
            Catalog.Table a = schema.byId().get(id.classifier());
            if (a == null || a.id() == t.id() || !schema.descends(t.def().name(), a.def().name())) {
                throw new EngineException(type + " is not below " + (a == null ? id : a.def().name())
                        + " in a hierarchy");
            }
        }
        return access(t, as, null, new Physical.UnderScan(id));
    }

    private Physical filter(Physical input, Expr predicate) {
        Compiled c = predicate(predicate, input.scope());
        if (input instanceof Physical.Access a && !(a.path() instanceof Physical.UnderScan)) {
            Expr both = a.predicate() == null ? predicate : new Expr.And(List.of(a.predicate(), predicate));
            return access(a.table(), a.as(), both, null);
        }
        if (input instanceof Physical.Access a) {
            Expr both = a.predicate() == null ? predicate : new Expr.And(List.of(a.predicate(), predicate));
            return access(a.table(), a.as(), both, (Physical.UnderScan) a.path());
        }
        return new Physical.Filter(input, predicate, c);
    }

    private Physical project(Physical input, List<Rel.Named> outputs, String as) {
        List<Compiled> compiled = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<ColumnType> types = new ArrayList<>();
        for (Rel.Named n : outputs) {
            if (names.contains(n.name())) {
                throw new EngineException("a projection names " + n.name() + " twice");
            }
            Compiled c = compile(n.expr(), input.scope());
            compiled.add(c);
            names.add(n.name());
            types.add(c.type());
        }
        return new Physical.Project(input, outputs, compiled, as, Map.of(as, new Shape(names, types, null)));
    }

    private Physical sort(Physical input, List<Rel.SortKey> keys) {
        List<Compiled> compiled = new ArrayList<>();
        for (Rel.SortKey k : keys) {
            Compiled c = compile(k.expr(), input.scope());
            if (!c.type().isOrdered()) {
                throw new EngineException("cannot sort by " + IrText.print(k.expr()) + ", a " + c.type());
            }
            compiled.add(c);
        }
        return new Physical.Sort(input, keys, compiled, -1);
    }

    private Physical limit(Physical input, long count, long offset) {
        if (input instanceof Physical.Sort s && s.topK() < 0) {
            long k = count > Long.MAX_VALUE - offset ? Long.MAX_VALUE : count + offset;
            input = new Physical.Sort(s.input(), s.keys(), s.compiled(), k);
        }
        return new Physical.Limit(input, count, offset);
    }

    private Physical fetch(Physical input, List<Rel.FetchPath> paths) {
        List<Physical.FetchPath> out = new ArrayList<>();
        for (Rel.FetchPath p : paths) {
            Shape s = input.scope().get(p.source());
            if (s == null || !s.entity()) {
                throw new EngineException("a fetch from " + p.source() + ", which is not an entity source here");
            }
            Catalog.Table t = s.table();
            List<Catalog.Table> tables = new ArrayList<>();
            for (String column : p.references()) {
                Catalog.Table from = t;
                RefDef r = from.def().references().stream().filter(x -> x.column().equals(column)).findFirst()
                        .orElseThrow(() -> new EngineException(from.def().name() + "." + column + " is not a reference"));
                t = schema.table(r.target()).orElseThrow(() -> new EngineException("no table " + r.target()));
                tables.add(t);
            }
            out.add(new Physical.FetchPath(p.source(), p.references(), tables));
        }
        return new Physical.Fetch(input, out);
    }

    /** Every fetch's sources must be what the query returns: a projection over a fetch would hide them. */
    private void checkFetches(Physical p, Map<String, Shape> top) {
        switch (p) {
            case Physical.Fetch f -> {
                for (Physical.FetchPath path : f.paths()) {
                    if (top.get(path.source()) == null || top.get(path.source()) != f.input().scope().get(path.source())) {
                        throw new EngineException("a fetch from " + path.source() + " under a projection");
                    }
                }
                checkFetches(f.input(), top);
            }
            case Physical.Filter f -> checkFetches(f.input(), top);
            case Physical.Project x -> checkFetches(x.input(), top);
            case Physical.Sort s -> checkFetches(s.input(), top);
            case Physical.Limit l -> checkFetches(l.input(), top);
            case Physical.Access a -> {
            }
        }
    }

    // ---- access paths ----

    /** A scan of {@code t} as {@code as}, under {@code under} if not null, filtered by {@code predicate}. */
    private Physical.Access access(Catalog.Table t, String as, Expr predicate, Physical.UnderScan under) {
        Map<String, Shape> scope = Map.of(as, Shape.of(t));
        Compiled residual = predicate == null ? null : predicate(predicate, scope);
        List<Physical.Candidate> candidates = new ArrayList<>();
        if (under != null) {
            candidates.add(new Physical.Candidate(under, UNDER));
        } else {
            List<Expr> conjuncts = new ArrayList<>();
            if (predicate != null) {
                flatten(predicate, conjuncts);
            }
            for (Expr c : conjuncts) {
                Object id = equality(c, as, Shape.ID, ColumnType.ID, t);
                if (id != null && Shape.of(t).index(Shape.ID) == -1) {
                    candidates.add(new Physical.Candidate(new Physical.IdLookup((Id) id), BY_ID));
                    break;
                }
            }
            List<SecondaryIndex> all = indexes.apply(t);
            for (SecondaryIndex idx : all) {
                if (t.isBuilding(idx.def().name())) {
                    continue;
                }
                KeyRange range = range(idx.def(), t, as, conjuncts);
                if (range != null) {
                    candidates.add(new Physical.Candidate(new Physical.IndexScan(idx.def().name(), range),
                            idx.cost(range)));
                }
            }
            candidates.add(new Physical.Candidate(new Physical.TableScan(), TABLE_SCAN));
        }
        int k = chooser.choose(candidates);
        if (k < 0 || k >= candidates.size()) {
            k = candidates.size() - 1;
        }
        Physical.Candidate chosen = candidates.get(k);
        return new Physical.Access(t, as, chosen.path(), chosen.cost(), predicate, residual, candidates, scope);
    }

    private static void flatten(Expr e, List<Expr> out) {
        if (e instanceof Expr.And(List<Expr> operands)) {
            operands.forEach(o -> flatten(o, out));
        } else {
            out.add(e);
        }
    }

    /** Whether {@code e} names {@code column} of the source {@code as}. */
    private static boolean names(Expr e, String as, String column) {
        return e instanceof Expr.Col(String source, String c) && c.equals(column)
                && (source.isEmpty() || source.equals(as));
    }

    /**
     * The value {@code c} requires {@code column} to equal, if it is {@code column = constant} of exactly the column's
     * type, not null; else {@code null}.
     */
    private Object equality(Expr c, String as, String column, ColumnType type, Catalog.Table t) {
        if (c instanceof Expr.Cmp(Expr.CmpOp op, Expr l, Expr r) && op == Expr.CmpOp.EQ) {
            Expr other = names(l, as, column) ? r : names(r, as, column) ? l : null;
            return other == null ? null : value(other, type);
        }
        return null;
    }

    /** The value of a constant expression of exactly {@code type}, not null; else {@code null}. */
    private Object value(Expr e, ColumnType type) {
        if (!constant(e)) {
            return null;
        }
        try {
            Compiled c = compile(e, Map.of());
            return c.type() == type ? constant(c) : null;
        } catch (EngineException | EvalException ignored) {
            return null;
        }
    }

    /**
     * The narrowest range of {@code index} the conjuncts allow: equalities on its leading columns, then one lower and
     * one upper bound on the next, or a text prefix on the first; {@code null} if they constrain none of it.
     */
    private KeyRange range(IndexDef index, Catalog.Table t, String as, List<Expr> conjuncts) {
        List<Object> eqs = new ArrayList<>();
        List<ColumnType> types = index.columns().stream().map(c -> t.def().columns().get(t.def().columnIndex(c)).type())
                .toList();
        for (int i = 0; i < index.columns().size(); i++) {
            Object v = null;
            for (Expr c : conjuncts) {
                v = equality(c, as, index.columns().get(i), types.get(i), t);
                if (v != null) {
                    break;
                }
            }
            if (v == null) {
                break;
            }
            eqs.add(v);
        }
        if (eqs.size() == index.columns().size()) {
            return KeyRange.equal(eqs.toArray());
        }
        String next = index.columns().get(eqs.size());
        ColumnType type = types.get(eqs.size());
        Object lo = null;
        Object hi = null;
        boolean loIn = true;
        boolean hiIn = true;
        for (Expr c : conjuncts) {
            if (!(c instanceof Expr.Cmp(Expr.CmpOp op, Expr l, Expr r))) {
                if (eqs.isEmpty() && type == ColumnType.TEXT && c instanceof Expr.StartsWith(Expr text, Expr prefix)
                        && names(text, as, next) && value(prefix, ColumnType.TEXT) instanceof String p && lo == null
                        && hi == null) {
                    return KeyRange.prefix(p);
                }
                continue;
            }
            boolean left = names(l, as, next);
            Expr other = left ? r : names(r, as, next) ? l : null;
            Object v = other == null ? null : value(other, type);
            if (v == null) {
                continue;
            }
            Expr.CmpOp o = left ? op : flip(op);
            if ((o == Expr.CmpOp.GT || o == Expr.CmpOp.GE) && lo == null) {
                lo = v;
                loIn = o == Expr.CmpOp.GE;
            } else if ((o == Expr.CmpOp.LT || o == Expr.CmpOp.LE) && hi == null) {
                hi = v;
                hiIn = o == Expr.CmpOp.LE;
            }
        }
        if (lo == null && hi == null) {
            return eqs.isEmpty() ? null : KeyRange.equal(eqs.toArray());
        }
        List<Object> from = lo == null ? (eqs.isEmpty() ? null : eqs) : plus(eqs, lo);
        List<Object> to = hi == null ? (eqs.isEmpty() ? null : eqs) : plus(eqs, hi);
        return KeyRange.range(from, lo == null || loIn, to, hi == null || hiIn);
    }

    private static List<Object> plus(List<Object> eqs, Object v) {
        List<Object> out = new ArrayList<>(eqs);
        out.add(v);
        return out;
    }

    private static Expr.CmpOp flip(Expr.CmpOp op) {
        return switch (op) {
            case LT -> Expr.CmpOp.GT;
            case LE -> Expr.CmpOp.GE;
            case GT -> Expr.CmpOp.LT;
            case GE -> Expr.CmpOp.LE;
            default -> op;
        };
    }

    // ---- expressions ----

    /** Whether {@code e} names no column, so it has one value for the whole query. */
    static boolean constant(Expr e) {
        return switch (e) {
            case Expr.Col c -> false;
            case Expr.Lit l -> true;
            case Expr.Cmp(Expr.CmpOp op, Expr l, Expr r) -> constant(l) && constant(r);
            case Expr.And(List<Expr> ops) -> ops.stream().allMatch(Planner::constant);
            case Expr.Or(List<Expr> ops) -> ops.stream().allMatch(Planner::constant);
            case Expr.Not(Expr o) -> constant(o);
            case Expr.IsNull(Expr o) -> constant(o);
            case Expr.Arith(Expr.ArithOp op, Expr l, Expr r) -> constant(l) && constant(r);
            case Expr.Neg(Expr o) -> constant(o);
            case Expr.Cast(Expr o, ColumnType t) -> constant(o);
            case Expr.StartsWith(Expr a, Expr b) -> constant(a) && constant(b);
            case Expr.In(Expr v, List<Expr> options) -> constant(v) && options.stream().allMatch(Planner::constant);
            case Expr.JsonPath(Expr json, List<Expr.Step> path, ColumnType as) -> constant(json);
        };
    }

    private static Object constant(Compiled c) {
        return c.eval((source, column) -> {
            throw new IllegalStateException("a constant names " + column);
        });
    }

    /** The scope a node's expressions see: each source's columns; an empty source is the only one. */
    static Scope scope(Map<String, Shape> sources) {
        return (source, column) -> {
            Shape s = source.isEmpty() && sources.size() == 1 ? sources.values().iterator().next() : sources.get(source);
            ColumnType t = s == null ? null : s.type(column);
            if (t == null) {
                throw new ExprException("no column " + (source.isEmpty() ? "" : source + ".") + column
                        + (source.isEmpty() && sources.size() > 1 ? ": name its source" : ""));
            }
            return t;
        };
    }

    private static Compiled compile(Expr e, Map<String, Shape> sources) {
        try {
            return Compiler.compile(e, scope(sources));
        } catch (ExprException x) {
            throw new EngineException(x.getMessage() + ": " + IrText.print(e), x);
        }
    }

    private static Compiled predicate(Expr e, Map<String, Shape> sources) {
        try {
            return Compiler.predicate(e, scope(sources));
        } catch (ExprException x) {
            throw new EngineException(x.getMessage(), x);
        }
    }

    // ---- EXPLAIN ----

    /** The plan as data, each node's choice with its cost. */
    public static Plan explain(Physical p) {
        return switch (p) {
            case Physical.Access a -> new Plan("access", a.table().def().name() + " as " + a.as() + " by "
                    + describe(a.path(), a) + (a.predicate() == null ? "" : " where " + IrText.print(a.predicate())),
                    a.cost(), List.of());
            case Physical.Filter f -> new Plan("filter", IrText.print(f.predicate()), 0, List.of(explain(f.input())));
            case Physical.Project x -> {
                StringBuilder d = new StringBuilder();
                for (Rel.Named n : x.outputs()) {
                    d.append(d.isEmpty() ? "" : " ").append('(').append(n.name()).append(' ')
                            .append(IrText.print(n.expr())).append(')');
                }
                yield new Plan("project", d + " as " + x.as(), 0, List.of(explain(x.input())));
            }
            case Physical.Sort s -> {
                StringBuilder d = new StringBuilder();
                for (Rel.SortKey k : s.keys()) {
                    d.append(d.isEmpty() ? "" : " ").append(k.descending() ? "(desc " : "(asc ")
                            .append(IrText.print(k.expr())).append(')');
                }
                yield s.topK() < 0 ? new Plan("sort", d.toString(), 0, List.of(explain(s.input())))
                        : new Plan("top-k", s.topK() + " " + d, 0, List.of(explain(s.input())));
            }
            case Physical.Limit l -> new Plan("limit", l.count() + " offset " + l.offset(), 0, List.of(explain(l.input())));
            case Physical.Fetch f -> {
                StringBuilder d = new StringBuilder();
                for (Physical.FetchPath path : f.paths()) {
                    d.append(d.isEmpty() ? "" : " ").append(path.source()).append('.')
                            .append(String.join(".", path.references()));
                }
                yield new Plan("fetch", d.toString(), 0, List.of(explain(f.input())));
            }
        };
    }

    private static String describe(Physical.Path path, Physical.Access a) {
        return switch (path) {
            case Physical.TableScan s -> "table scan";
            case Physical.IdLookup(Id id) -> "id " + id;
            case Physical.UnderScan(Id ancestor) -> "under " + ancestor;
            case Physical.IndexScan(String index, KeyRange range) -> "index " + index + " " + describe(range, index, a);
        };
    }

    private static String describe(KeyRange range, String index, Physical.Access a) {
        IndexDef def = a.table().def().allIndexes().stream().filter(i -> i.name().equals(index)).findFirst()
                .orElseThrow();
        List<ColumnType> types = def.columns().stream()
                .map(c -> a.table().def().columns().get(a.table().def().columnIndex(c)).type()).toList();
        return switch (range) {
            case KeyRange.All x -> "all";
            case KeyRange.Equal(List<Object> values) -> "= " + tuple(values, types);
            case KeyRange.TextPrefix(String p) -> "prefix " + IrText.print(new Expr.Lit(ColumnType.TEXT, p));
            case KeyRange.Range(List<?> from, boolean fi, List<?> to, boolean ti) ->
                    (from == null ? "(-inf" : (fi ? "[" : "(") + tuple(from, types)) + ", "
                            + (to == null ? "+inf)" : tuple(to, types) + (ti ? "]" : ")"));
            case KeyRange.Between(List<?> from, List<?> to) -> "[" + tuple(from, types) + ", " + tuple(to, types) + ")";
        };
    }

    private static String tuple(List<?> values, List<ColumnType> types) {
        StringBuilder out = new StringBuilder("(");
        for (int i = 0; i < values.size(); i++) {
            out.append(i == 0 ? "" : " ").append(IrText.print(new Expr.Lit(types.get(i), values.get(i))));
        }
        return out.append(')').toString();
    }
}
