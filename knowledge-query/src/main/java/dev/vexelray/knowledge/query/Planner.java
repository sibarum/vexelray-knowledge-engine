package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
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
import dev.vexelray.knowledge.txn.Access;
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
 * <p>Joins keep the order written. An equi-join is a hash join, building the side estimated smaller (the right side
 * of a left join); a {@code Follow} looks each reference up by ID; {@code With} and {@code Without} look the
 * extension up by the base's key. A filter over a join, follow, extension or hop pushes each conjunct naming only the
 * left (or, for an inner join, only the right) side's sources into that side.
 *
 * <p>A hop (slice 3 plan §7.5) resolves its graph and labels at the snapshot and gives each label, in each direction,
 * an adjacency path: a reference's own column going out, a reverse index going in or along an edge table, or, for a
 * co-located edge table's out-edges, the range under the node. Where there are two, the chooser picks, as for scans.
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
    private final dev.vexelray.knowledge.vector.VectorIndexPlugins plugins;
    /** What the query's role may do; {@code null} for one that may do everything. */
    private final Access access;

    private Planner(Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes, Chooser chooser,
                    dev.vexelray.knowledge.vector.VectorIndexPlugins plugins, Access access) {
        this.access = access;
        this.schema = access == null ? schema : access.visible();
        this.indexes = indexes;
        this.chooser = chooser;
        this.plugins = plugins;
    }

    /**
     * The physical plan for {@code query} against {@code schema}.
     *
     * @param indexes each table's indexes, in {@code allIndexes} order
     * @throws EngineException if it does not analyse
     */
    public static Physical plan(Rel query, Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes,
                                Chooser chooser) {
        return plan(query, schema, indexes, chooser, dev.vexelray.knowledge.vector.VectorIndexPlugins.builtIn());
    }

    /**
     * The physical plan for {@code query}, its vector searches offered the indexes {@code plugins} can serve
     * (architecture.md §10, §17 Q25): a declared index whose kind has no plugin here is not offered.
     */
    public static Physical plan(Rel query, Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes,
                                Chooser chooser, dev.vexelray.knowledge.vector.VectorIndexPlugins plugins) {
        return plan(query, schema, indexes, chooser, plugins, null);
    }

    /**
     * The physical plan for {@code query} as a role that may do what {@code access} says (M6 plan §6.4): it is planned
     * against the schema the role sees, so a table, graph or space it may not see is absent (A-20); and every column it
     * names needs {@code SELECT}, as does every column of a row it returns or fetches whole (A-5).
     *
     * @param access what the role may do, or {@code null} for a role that may do everything
     * @throws dev.vexelray.knowledge.api.security.AccessDenied if it names a column, or reads a row, it may not read
     */
    public static Physical plan(Rel query, Catalog.Schema schema, Function<Catalog.Table, List<SecondaryIndex>> indexes,
                                Chooser chooser, dev.vexelray.knowledge.vector.VectorIndexPlugins plugins,
                                Access access) {
        Planner p = new Planner(schema, indexes, chooser, plugins, access);
        Physical plan = p.build(query);
        p.checkFetches(plan, plan.scope());
        for (Shape s : plan.scope().values()) {
            if (s.entity()) {
                p.whole(s.table());
            }
        }
        return plan;
    }

    /** Refuses reading {@code column} of {@code t} without {@code SELECT} on it. */
    private void reads(Catalog.Table t, String column) {
        if (access != null && column != null) {
            access.require(dev.vexelray.knowledge.api.security.Action.SELECT, t.def().name(), List.of(column));
        }
    }

    /** Refuses reading {@code t}'s rows whole without {@code SELECT} on every column (A-5). */
    private void whole(Catalog.Table t) {
        if (access != null) {
            access.require(dev.vexelray.knowledge.api.security.Action.SELECT, t.def().name(),
                    t.def().columns().stream().map(dev.vexelray.knowledge.api.ColumnDef::name).toList());
        }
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
            case Rel.Join(Rel.JoinKind kind, Rel left, Rel right, Expr on) -> join(kind, build(left), build(right), on);
            case Rel.Follow(Rel input, String source, String reference, String as, Rel.JoinKind kind) ->
                    follow(build(input), source, reference, as, kind);
            case Rel.With(Rel input, String source, String extension, String as) ->
                    extension(build(input), source, extension, as, true);
            case Rel.Without(Rel input, String source, String extension) ->
                    extension(build(input), source, extension, null, false);
            case Rel.GroupBy(Rel input, List<Rel.Named> keys, List<Rel.Agg> aggregates, String as) ->
                    group(build(input), keys, aggregates, as);
            case Rel.Expand x -> expand(build(x.input()), x);
            case Rel.Reach x -> reach(build(x.input()), x);
            case Rel.Distinct x -> distinct(build(x.input()), x.keys());
            case Rel.Nearest x -> nearest(build(x.input()), x);
        };
    }

    /** Two scopes side by side; a source name may be bound once. */
    private static Map<String, Shape> merge(Map<String, Shape> a, Map<String, Shape> b) {
        Map<String, Shape> out = new java.util.LinkedHashMap<>(a);
        for (Map.Entry<String, Shape> e : b.entrySet()) {
            if (out.put(e.getKey(), e.getValue()) != null) {
                throw new EngineException("two sources are named " + e.getKey());
            }
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    private Physical join(Rel.JoinKind kind, Physical left, Physical right, Expr on) {
        Map<String, Shape> scope = merge(left.scope(), right.scope());
        predicate(on, scope);
        List<Expr> conjuncts = new ArrayList<>();
        flatten(on, conjuncts);
        List<Compiled> leftKeys = new ArrayList<>();
        List<Compiled> rightKeys = new ArrayList<>();
        List<ColumnType> types = new ArrayList<>();
        List<Expr> rest = new ArrayList<>();
        for (Expr c : conjuncts) {
            if (c instanceof Expr.Cmp(Expr.CmpOp op, Expr a, Expr b) && op == Expr.CmpOp.EQ) {
                java.util.Set<String> sa = sources(a);
                java.util.Set<String> sb = sources(b);
                Expr l = null;
                Expr r = null;
                if (!sa.isEmpty() && !sb.isEmpty()) {
                    if (left.scope().keySet().containsAll(sa) && right.scope().keySet().containsAll(sb)) {
                        l = a;
                        r = b;
                    } else if (left.scope().keySet().containsAll(sb) && right.scope().keySet().containsAll(sa)) {
                        l = b;
                        r = a;
                    }
                }
                if (l != null) {
                    Compiled cl = compile(l, left.scope());
                    Compiled cr = compile(r, right.scope());
                    leftKeys.add(cl);
                    rightKeys.add(cr);
                    types.add(promote(cl.type(), cr.type()));
                    continue;
                }
            }
            rest.add(c);
        }
        if (leftKeys.isEmpty()) {
            throw new EngineException("a join needs an equality between an expression of each side: "
                    + IrText.print(on));
        }
        Expr residual = and(rest);
        boolean buildLeft = kind == Rel.JoinKind.INNER && estimate(left) < estimate(right);
        return new Physical.HashJoin(kind, left, right, leftKeys, rightKeys, types, on,
                residual == null ? null : predicate(residual, scope), buildLeft, scope);
    }

    private static Expr and(List<Expr> conjuncts) {
        return conjuncts.isEmpty() ? null : conjuncts.size() == 1 ? conjuncts.getFirst() : new Expr.And(conjuncts);
    }

    /** The type two sides of {@code =} compare as: their own if equal, else the numeric promotion. */
    static ColumnType promote(ColumnType a, ColumnType b) {
        if (a == b) {
            return a;
        }
        java.util.Set<ColumnType> numeric = java.util.EnumSet.of(ColumnType.INT4, ColumnType.INT8, ColumnType.DECIMAL,
                ColumnType.FLOAT8);
        if (!numeric.contains(a) || !numeric.contains(b)) {
            throw new EngineException("a join cannot compare " + a + " with " + b);
        }
        if (a == ColumnType.FLOAT8 || b == ColumnType.FLOAT8) {
            return ColumnType.FLOAT8;
        }
        return a == ColumnType.DECIMAL || b == ColumnType.DECIMAL ? ColumnType.DECIMAL : ColumnType.INT8;
    }

    /** A rough row count, to pick a hash join's build side: no statistics yet, so the access path's cost. */
    static long estimate(Physical p) {
        return switch (p) {
            case Physical.Access a -> a.cost();
            case Physical.Filter f -> Math.max(1, estimate(f.input()) / 2);
            case Physical.Limit l -> Math.min(l.count(), estimate(l.input()));
            case Physical.HashJoin j -> Math.max(estimate(j.left()), estimate(j.right()));
            case Physical.Group g -> Math.max(1, estimate(g.input()) / 2);
            case Physical.Project x -> estimate(x.input());
            case Physical.Sort s -> estimate(s.input());
            case Physical.Fetch x -> estimate(x.input());
            case Physical.Follow x -> estimate(x.input());
            case Physical.Extension x -> estimate(x.input());
            case Physical.Expand x -> estimate(x.input()) > Long.MAX_VALUE / 4 ? Long.MAX_VALUE : estimate(x.input()) * 4;
            case Physical.Distinct x -> estimate(x.input());
            case Physical.Reach x -> estimate(x.input()) > Long.MAX_VALUE / 16 ? Long.MAX_VALUE : estimate(x.input()) * 16;
            case Physical.Nearest x -> Math.min(x.k(), estimate(x.input()));
        };
    }

    // ---- traversals ----

    /** What reading one node's out-edges as one range under it costs, for a co-located edge table. */
    static final long BY_SUBTREE = 10;
    /** What reading one node's edges through a reverse index costs: the index range, then each row by ID. */
    static final long BY_REVERSE_INDEX = 20;

    /** The table a reference column of {@code t} names. */
    private Catalog.Table target(Catalog.Table t, String column) {
        RefDef r = t.def().references().stream().filter(x -> x.column().equals(column)).findFirst()
                .orElseThrow(() -> new EngineException(t.def().name() + "." + column + " is not a reference"));
        return schema.table(r.target()).orElseThrow(() -> new EngineException("no table " + r.target()));
    }

    /**
     * A traversal step's labels, analysed: the source's table, its legs (out-legs in label order, then in-legs), the
     * node types and edge tables they reach.
     */
    private record Step(String graph, Catalog.Table node, List<Physical.Leg> legs, java.util.Set<String> far,
                        java.util.Set<String> edgeTables, boolean anyReference) {
    }

    /**
     * Analyses a traversal step (slice 3 plan §7.5): the graph and its labels at the snapshot; the source must be an
     * entity of a node type of the graph, and every label must lead from it in the direction asked. Each label in each
     * direction gets an adjacency path.
     *
     * @param what "a hop" or "a reach", for messages
     */
    private Step step(Physical input, String source, String graph, List<String> labels, Rel.Direction direction,
                      String what) {
        Shape s = input.scope().get(source);
        if (s == null || !s.entity()) {
            throw new EngineException(what + " from " + source + ", which is not an entity source here");
        }
        GraphDef g = schema.graph(graph).orElseThrow(() -> new EngineException("no graph " + graph));
        String node = s.table().def().name();
        if (!g.nodes().contains(node)) {
            throw new EngineException(node + " is not a node of graph " + g.name());
        }
        List<Physical.Leg> outs = new ArrayList<>();
        List<Physical.Leg> ins = new ArrayList<>();
        java.util.Set<String> farTables = new java.util.TreeSet<>();
        java.util.Set<String> edgeTables = new java.util.TreeSet<>();
        boolean anyReference = false;
        String dir = direction.name().toLowerCase(java.util.Locale.ROOT);
        for (String name : labels) {
            GraphDef.Label l = g.label(name).orElseThrow(() -> new EngineException("graph " + g.name()
                    + " has no label " + name));
            Catalog.Table t = schema.table(l.table()).orElseThrow(() -> new EngineException("no table " + l.table()));
            if (l.isReference()) {
                reads(t, l.column());
            } else if (t.def().isEdge()) {
                reads(t, t.def().edge().source());
                reads(t, t.def().edge().target());
            }
            String nearOut;
            String farOut;
            Catalog.Table from;
            Catalog.Table to;
            if (l.isReference()) {
                anyReference = true;
                nearOut = null;
                farOut = l.column();
                from = t;
                to = target(t, l.column());
            } else {
                if (!t.def().isEdge()) {
                    throw new EngineException("label " + name + ": " + t.def().name() + " is not an edge table");
                }
                edgeTables.add(t.def().name());
                nearOut = t.def().edge().source();
                farOut = t.def().edge().target();
                from = target(t, nearOut);
                to = target(t, farOut);
            }
            boolean out = direction != Rel.Direction.IN && from.def().name().equals(node);
            boolean in = direction != Rel.Direction.OUT && to.def().name().equals(node);
            if (!out && !in) {
                throw new EngineException("label " + name + " does not lead from " + node + " going " + dir);
            }
            if (out) {
                outs.add(leg(name, true, t, l.isReference(), nearOut, farOut, to, false));
                farTables.add(to.def().name());
            }
            if (in) {
                // A reference followed in: the referring rows, found by its reverse index, are the far nodes.
                ins.add(leg(name, false, t, l.isReference(), l.isReference() ? l.column() : farOut,
                        l.isReference() ? null : nearOut, from, out));
                farTables.add(from.def().name());
            }
        }
        if (farTables.size() != 1) {
            throw new EngineException(what + " from " + node + " along " + labels + " going " + dir
                    + " reaches several node types, " + farTables + ": one step leads to one type");
        }
        List<Physical.Leg> legs = new ArrayList<>(outs);
        legs.addAll(ins);
        return new Step(g.name(), s.table(), legs, farTables, edgeTables, anyReference);
    }

    /** Analyses a hop: one step, whose labels all lead to one node type (§4), its edge bound only along one table. */
    private Physical expand(Physical input, Rel.Expand x) {
        Step st = step(input, x.source(), x.graph(), x.labels(), x.direction(), "a hop");
        Map<String, Shape> bound = new java.util.LinkedHashMap<>();
        if (x.edgeAs() != null) {
            if (st.anyReference() || st.edgeTables().size() != 1) {
                throw new EngineException("a hop binds its edge as " + x.edgeAs() + " only along edges of one table, "
                        + "not " + x.labels());
            }
            bound.put(x.edgeAs(), Shape.of(schema.table(st.edgeTables().iterator().next()).orElseThrow()));
        }
        bound.put(x.nodeAs(), Shape.of(st.legs().getFirst().farTable()));
        return new Physical.Expand(input, x.source(), st.graph(), st.legs(), x.edgeAs(), x.nodeAs(), x.kind(),
                merge(input.scope(), bound));
    }

    /** The shape of a reach's depth binding: one {@code int4} column, {@code depth}. */
    static final Shape DEPTH = new Shape(List.of("depth"), List.of(ColumnType.INT4), null);

    /**
     * Analyses a reach: a step whose labels each lead from the source's node type back to that type (§4), so every
     * node it reaches can be expanded in turn.
     */
    private Physical reach(Physical input, Rel.Reach x) {
        Step st = step(input, x.source(), x.graph(), x.labels(), x.direction(), "a reach");
        String node = st.node().def().name();
        if (!st.far().equals(java.util.Set.of(node))) {
            throw new EngineException("a reach from " + node + " along " + x.labels() + " leads to " + st.far()
                    + ": each label must lead from " + node + " back to " + node);
        }
        Map<String, Shape> bound = new java.util.LinkedHashMap<>();
        bound.put(x.nodeAs(), Shape.of(st.node()));
        if (x.depthAs() != null) {
            bound.put(x.depthAs(), DEPTH);
        }
        return new Physical.Reach(input, x.source(), st.graph(), st.legs(), x.min(), x.max(), x.nodeAs(), x.depthAs(),
                merge(input.scope(), bound));
    }

    /** One leg, its adjacency path chosen among those that can read it. */
    private Physical.Leg leg(String label, boolean out, Catalog.Table t, boolean reference, String near, String far,
                             Catalog.Table farTable, boolean skipLoops) {
        List<Physical.Candidate> candidates = new ArrayList<>();
        if (reference && out) {
            candidates.add(new Physical.Candidate(new Physical.ByColumn(far), BY_ID));
        } else {
            if (out && t.def().coLocated()) {
                candidates.add(new Physical.Candidate(new Physical.BySubtree(), BY_SUBTREE));
            }
            candidates.add(new Physical.Candidate(new Physical.ByReverseIndex(t.def().name() + "__" + near),
                    BY_REVERSE_INDEX));
        }
        int k = chooser.choose(candidates);
        if (k < 0 || k >= candidates.size()) {
            k = candidates.size() - 1;
        }
        Physical.Candidate chosen = candidates.get(k);
        return new Physical.Leg(label, out, t, reference, near, far, farTable, skipLoops,
                (Physical.Adjacency) chosen.path(), chosen.cost(), candidates);
    }

    // ---- vectors ----

    /** The shape of a nearest's score binding: one {@code float8} column, {@code score}. */
    static final Shape SCORE = new Shape(List.of("score"), List.of(ColumnType.FLOAT8), null);

    /**
     * Analyses a nearest (slice 4 plan §7.7): its source is an entity source, its space resolves at the snapshot and
     * applies to the source's type, and the query vector fits it. Its paths: each input row's vector by key; and, over
     * a filtered scan of that type, every vector of the space's table with the filter applied to each entity.
     */
    private Physical nearest(Physical input, Rel.Nearest x) {
        Shape s = input.scope().get(x.source());
        if (s == null || !s.entity()) {
            throw new EngineException("a nearest of " + x.source() + ", which is not an entity source here");
        }
        whole(s.table());
        String table = s.table().def().name();
        dev.vexelray.knowledge.api.EmbeddingDef space = Spaces.resolve(schema, x.space(), table, x.query());
        Catalog.Table vectors = schema.table(space.storage(table))
                .orElseThrow(() -> new EngineException("no vector table " + space.storage(table)));
        long rows = estimate(input);
        List<Physical.Candidate> candidates = new ArrayList<>();
        candidates.add(new Physical.Candidate(new Physical.FlatInput(),
                rows > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : 2 * rows));
        if (input instanceof Physical.Access a && !(a.path() instanceof Physical.UnderScan)) {
            candidates.add(new Physical.Candidate(new Physical.FlatSpace(), 2 * TABLE_SCAN));
            for (dev.vexelray.knowledge.api.EmbeddingDef.VectorIndex v : space.indexes()) {
                dev.vexelray.knowledge.vector.VectorIndexPlugin plugin = plugins.get(v.kind()).orElse(null);
                if (plugin == null) {
                    continue;
                }
                boolean same = v.metric() == x.mode();
                int over = dev.vexelray.knowledge.api.EmbeddingDef.OVER_FETCH;
                long want = same ? x.k() : x.k() > Long.MAX_VALUE / over ? Long.MAX_VALUE : over * x.k();
                int beam = plugin.beam(v, want);
                long cost = plugin.cost(v, want);
                candidates.add(new Physical.Candidate(new Physical.IndexSearch(v.kind(), v.metric(), beam, want,
                        plugin.describe(v, beam)), same ? cost : cost > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : 2 * cost));
            }
        }
        int k = chooser.choose(candidates);
        if (k < 0 || k >= candidates.size()) {
            k = candidates.size() - 1;
        }
        Physical.Candidate chosen = candidates.get(k);
        Map<String, Shape> scope = x.scoreAs() == null ? input.scope()
                : merge(input.scope(), Map.of(x.scoreAs(), SCORE));
        return new Physical.Nearest(input, x.source(), space, vectors, x.mode(), x.query(), x.k(), x.scoreAs(),
                (Physical.VectorPath) chosen.path(), chosen.cost(), candidates, scope);
    }

    private Physical distinct(Physical input, List<Expr> keys) {
        List<Compiled> compiled = new ArrayList<>();
        for (Expr k : keys) {
            compiled.add(compile(k, input.scope()));
        }
        return new Physical.Distinct(input, keys, compiled);
    }

    private Physical follow(Physical input, String source, String column, String as, Rel.JoinKind kind) {
        Shape s = input.scope().get(source);
        if (s == null || !s.entity()) {
            throw new EngineException("a follow from " + source + ", which is not an entity source here");
        }
        RefDef r = s.table().def().references().stream().filter(x -> x.column().equals(column)).findFirst()
                .orElseThrow(() -> new EngineException(s.table().def().name() + "." + column + " is not a reference"));
        reads(s.table(), column);
        Catalog.Table target = schema.table(r.target()).orElseThrow(() -> new EngineException("no table " + r.target()));
        return new Physical.Follow(input, source, column, target, as, kind,
                merge(input.scope(), Map.of(as, Shape.of(target))));
    }

    private Physical extension(Physical input, String source, String extension, String as, boolean with) {
        Shape s = input.scope().get(source);
        if (s == null || !s.entity()) {
            throw new EngineException("an extension of " + source + ", which is not an entity source here");
        }
        Catalog.Table x = schema.table(extension).orElseThrow(() -> new EngineException("no table " + extension));
        if (!s.table().def().name().equals(x.def().extensionOf())) {
            throw new EngineException(extension + " is not an extension of " + s.table().def().name());
        }
        return new Physical.Extension(input, source, x, as, with,
                with ? merge(input.scope(), Map.of(as, Shape.of(x))) : input.scope());
    }

    private Physical group(Physical input, List<Rel.Named> keys, List<Rel.Agg> aggregates, String as) {
        List<String> names = new ArrayList<>();
        List<ColumnType> types = new ArrayList<>();
        List<Compiled> keyCompiled = new ArrayList<>();
        for (Rel.Named k : keys) {
            Compiled c = compile(k.expr(), input.scope());
            keyCompiled.add(c);
            names.add(k.name());
            types.add(c.type());
        }
        List<Compiled> args = new ArrayList<>();
        for (Rel.Agg a : aggregates) {
            Compiled c = a.arg() == null ? null : compile(a.arg(), input.scope());
            args.add(c);
            names.add(a.name());
            types.add(aggregateType(a.fn(), c == null ? null : c.type()));
        }
        if (new java.util.HashSet<>(names).size() != names.size()) {
            throw new EngineException("a grouping names an output twice: " + names);
        }
        return new Physical.Group(input, keys, keyCompiled, aggregates, args, as,
                Map.of(as, new Shape(names, types, null)));
    }

    /** What an aggregate gives: a count is int8; a sum of integers int8, an average of them or of decimals decimal. */
    static ColumnType aggregateType(Rel.AggFn fn, ColumnType arg) {
        ColumnType t = switch (fn) {
            case COUNT -> ColumnType.INT8;
            case SUM -> arg == ColumnType.INT4 || arg == ColumnType.INT8 ? ColumnType.INT8
                    : arg == ColumnType.DECIMAL || arg == ColumnType.FLOAT8 ? arg : null;
            case MIN, MAX -> arg.isOrdered() ? arg : null;
            case AVG -> arg == ColumnType.INT4 || arg == ColumnType.INT8 || arg == ColumnType.DECIMAL ? ColumnType.DECIMAL
                    : arg == ColumnType.FLOAT8 ? arg : null;
        };
        if (t == null) {
            throw new EngineException(fn.name().toLowerCase(java.util.Locale.ROOT) + " of " + arg);
        }
        return t;
    }

    /** The sources an expression names; an unqualified column names the empty source. */
    static java.util.Set<String> sources(Expr e) {
        java.util.Set<String> out = new java.util.HashSet<>();
        collect(e, out);
        return out;
    }

    private static void collect(Expr e, java.util.Set<String> out) {
        switch (e) {
            case Expr.Col(String source, String column) -> out.add(source);
            case Expr.Lit l -> {
            }
            case Expr.Cmp(Expr.CmpOp op, Expr l, Expr r) -> {
                collect(l, out);
                collect(r, out);
            }
            case Expr.And(List<Expr> ops) -> ops.forEach(o -> collect(o, out));
            case Expr.Or(List<Expr> ops) -> ops.forEach(o -> collect(o, out));
            case Expr.Not(Expr o) -> collect(o, out);
            case Expr.IsNull(Expr o) -> collect(o, out);
            case Expr.Arith(Expr.ArithOp op, Expr l, Expr r) -> {
                collect(l, out);
                collect(r, out);
            }
            case Expr.Neg(Expr o) -> collect(o, out);
            case Expr.Cast(Expr o, ColumnType t) -> collect(o, out);
            case Expr.StartsWith(Expr a, Expr b) -> {
                collect(a, out);
                collect(b, out);
            }
            case Expr.In(Expr v, List<Expr> options) -> {
                collect(v, out);
                options.forEach(o -> collect(o, out));
            }
            case Expr.JsonPath(Expr json, List<Expr.Step> path, ColumnType as) -> collect(json, out);
            case Expr.Similarity s -> out.add(s.source());
        }
    }

    /**
     * Pushes the conjuncts of a filter over a join, follow or extension that name only one side's sources into that
     * side: any to the left; for an inner join, also to the right. Null if none move.
     */
    private Physical pushDown(Physical input, Expr predicate) {
        Physical left = switch (input) {
            case Physical.HashJoin j -> j.left();
            case Physical.Follow x -> x.input();
            case Physical.Extension x -> x.input();
            case Physical.Expand x -> x.input();
            case Physical.Reach x -> x.input();
            default -> null;
        };
        if (left == null) {
            return null;
        }
        List<Expr> conjuncts = new ArrayList<>();
        flatten(predicate, conjuncts);
        List<Expr> toLeft = new ArrayList<>();
        List<Expr> toRight = new ArrayList<>();
        List<Expr> stay = new ArrayList<>();
        for (Expr c : conjuncts) {
            java.util.Set<String> s = sources(c);
            if (!s.isEmpty() && left.scope().keySet().containsAll(s)) {
                toLeft.add(c);
            } else if (input instanceof Physical.HashJoin j && j.kind() == Rel.JoinKind.INNER && !s.isEmpty()
                    && j.right().scope().keySet().containsAll(s)) {
                toRight.add(c);
            } else {
                stay.add(c);
            }
        }
        if (toLeft.isEmpty() && toRight.isEmpty()) {
            return null;
        }
        Physical newLeft = toLeft.isEmpty() ? left : filter(left, and(toLeft));
        Physical node = switch (input) {
            case Physical.HashJoin j -> join(j.kind(), newLeft, toRight.isEmpty() ? j.right()
                    : filter(j.right(), and(toRight)), j.on());
            case Physical.Follow x -> new Physical.Follow(newLeft, x.source(), x.column(), x.target(), x.as(), x.kind(),
                    merge(newLeft.scope(), Map.of(x.as(), x.scope().get(x.as()))));
            case Physical.Extension x -> new Physical.Extension(newLeft, x.source(), x.extension(), x.as(), x.with(),
                    x.with() ? merge(newLeft.scope(), Map.of(x.as(), x.scope().get(x.as()))) : newLeft.scope());
            case Physical.Expand x -> {
                Map<String, Shape> bound = new java.util.LinkedHashMap<>(x.scope());
                bound.keySet().removeAll(x.input().scope().keySet());
                yield new Physical.Expand(newLeft, x.source(), x.graph(), x.legs(), x.edgeAs(), x.nodeAs(), x.kind(),
                        merge(newLeft.scope(), bound));
            }
            case Physical.Reach x -> {
                Map<String, Shape> bound = new java.util.LinkedHashMap<>(x.scope());
                bound.keySet().removeAll(x.input().scope().keySet());
                yield new Physical.Reach(newLeft, x.source(), x.graph(), x.legs(), x.min(), x.max(), x.nodeAs(),
                        x.depthAs(), merge(newLeft.scope(), bound));
            }
            default -> throw new IllegalStateException();
        };
        Expr above = and(stay);
        return above == null ? node : new Physical.Filter(node, above, predicate(above, node.scope()));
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
        Physical pushed = pushDown(input, predicate);
        if (pushed != null) {
            return pushed;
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
                reads(from, column);
                t = schema.table(r.target()).orElseThrow(() -> new EngineException("no table " + r.target()));
                tables.add(t);
                whole(t);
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
                    if (top.get(path.source()) == null
                            || !top.get(path.source()).equals(f.input().scope().get(path.source()))) {
                        throw new EngineException("a fetch from " + path.source() + " under a projection");
                    }
                }
                checkFetches(f.input(), top);
            }
            case Physical.Filter f -> checkFetches(f.input(), top);
            case Physical.Project x -> checkFetches(x.input(), top);
            case Physical.Sort s -> checkFetches(s.input(), top);
            case Physical.Limit l -> checkFetches(l.input(), top);
            case Physical.HashJoin j -> {
                checkFetches(j.left(), top);
                checkFetches(j.right(), top);
            }
            case Physical.Follow x -> checkFetches(x.input(), top);
            case Physical.Extension x -> checkFetches(x.input(), top);
            case Physical.Group g -> checkFetches(g.input(), top);
            case Physical.Expand x -> checkFetches(x.input(), top);
            case Physical.Distinct x -> checkFetches(x.input(), top);
            case Physical.Reach x -> checkFetches(x.input(), top);
            case Physical.Nearest x -> checkFetches(x.input(), top);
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
            case Expr.Similarity s -> false;
        };
    }

    private static Object constant(Compiled c) {
        return c.eval((source, column) -> {
            throw new IllegalStateException("a constant names " + column);
        });
    }

    /**
     * The scope a node's expressions see: each source's columns, an empty source being the only one; and a
     * similarity checked against the spaces at the snapshot (slice 4 plan §7.7).
     */
    Scope scope(Map<String, Shape> sources) {
        return new Scope() {
            @Override
            public ColumnType typeOf(String source, String column) {
                Shape s = source.isEmpty() && sources.size() == 1 ? sources.values().iterator().next()
                        : sources.get(source);
                ColumnType t = s == null ? null : s.type(column);
                if (t == null) {
                    throw new ExprException("no column " + (source.isEmpty() ? "" : source + ".") + column
                            + (source.isEmpty() && sources.size() > 1 ? ": name its source" : ""));
                }
                if (s.entity() && s.index(column) >= 0) {
                    reads(s.table(), column);
                }
                return t;
            }

            @Override
            public void similarity(Expr.Similarity x) {
                Shape s = sources.get(x.source());
                if (s == null || !s.entity()) {
                    throw new ExprException("a similarity of " + x.source() + ", which is not an entity source here");
                }
                whole(s.table());
                Spaces.resolve(schema, x.space(), s.table().def().name(), x.query());
            }
        };
    }

    private Compiled compile(Expr e, Map<String, Shape> sources) {
        try {
            return Compiler.compile(e, scope(sources));
        } catch (ExprException x) {
            throw new EngineException(x.getMessage() + ": " + IrText.print(e), x);
        }
    }

    private Compiled predicate(Expr e, Map<String, Shape> sources) {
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
            case Physical.HashJoin j -> new Plan("hash-join", j.kind().name().toLowerCase(java.util.Locale.ROOT)
                    + " on " + IrText.print(j.on()) + " build " + (j.buildLeft() ? "left" : "right"), 0,
                    List.of(explain(j.left()), explain(j.right())));
            case Physical.Follow x -> new Plan("follow", x.source() + "." + x.column() + " as " + x.as() + " "
                    + x.kind().name().toLowerCase(java.util.Locale.ROOT), 0, List.of(explain(x.input())));
            case Physical.Extension x -> new Plan(x.with() ? "with" : "without", x.source() + " "
                    + x.extension().def().name() + (x.with() ? " as " + x.as() : ""), 0, List.of(explain(x.input())));
            case Physical.Group g -> {
                StringBuilder d = new StringBuilder();
                for (Rel.Named k : g.keys()) {
                    d.append(d.isEmpty() ? "" : " ").append('(').append(k.name()).append(' ')
                            .append(IrText.print(k.expr())).append(')');
                }
                for (Rel.Agg a : g.aggregates()) {
                    d.append(d.isEmpty() ? "" : " ").append('(').append(a.name()).append(' ')
                            .append(a.fn().name().toLowerCase(java.util.Locale.ROOT))
                            .append(a.arg() == null ? "" : " " + IrText.print(a.arg())).append(')');
                }
                yield new Plan("group", d + " as " + g.as(), 0, List.of(explain(g.input())));
            }
            case Physical.Fetch f -> {
                StringBuilder d = new StringBuilder();
                for (Physical.FetchPath path : f.paths()) {
                    d.append(d.isEmpty() ? "" : " ").append(path.source()).append('.')
                            .append(String.join(".", path.references()));
                }
                yield new Plan("fetch", d.toString(), 0, List.of(explain(f.input())));
            }
            case Physical.Expand x -> {
                StringBuilder d = new StringBuilder(x.source()).append(' ').append(x.graph());
                long cost = legs(d, x.legs());
                d.append(" as ").append(x.edgeAs() == null ? "" : x.edgeAs() + " ").append(x.nodeAs()).append(' ')
                        .append(x.kind().name().toLowerCase(java.util.Locale.ROOT));
                yield new Plan("expand", d.toString(), cost, List.of(explain(x.input())));
            }
            case Physical.Reach x -> {
                StringBuilder d = new StringBuilder(x.source()).append(' ').append(x.graph());
                long cost = legs(d, x.legs());
                d.append(" depth ").append(x.min()).append("..").append(x.max()).append(" as ").append(x.nodeAs())
                        .append(x.depthAs() == null ? "" : " " + x.depthAs());
                yield new Plan("reach", d.toString(), cost, List.of(explain(x.input())));
            }
            case Physical.Distinct x -> {
                StringBuilder d = new StringBuilder();
                for (Expr k : x.keys()) {
                    d.append(d.isEmpty() ? "" : " ").append(IrText.print(k));
                }
                yield new Plan("distinct", d.toString(), 0, List.of(explain(x.input())));
            }
            case Physical.Nearest x -> new Plan("nearest", x.source() + " " + x.space().key() + " " + x.mode().text()
                    + " k " + x.k() + " by " + describe(x.path(), x) + (x.scoreAs() == null ? "" : " as " + x.scoreAs()),
                    x.cost(), List.of(explain(x.input())));
        };
    }

    private static String describe(Physical.Path path, Physical.Access a) {
        return switch (path) {
            case Physical.TableScan s -> "table scan";
            case Physical.IdLookup(Id id) -> "id " + id;
            case Physical.UnderScan(Id ancestor) -> "under " + ancestor;
            case Physical.IndexScan(String index, KeyRange range) -> "index " + index + " " + describe(range, index, a);
            case Physical.Adjacency x -> describe(x, a.table());
            case Physical.VectorPath x -> throw new IllegalStateException("a vector path on a scan");
        };
    }

    /** A nearest's path, as {@code EXPLAIN} names it. */
    public static String describe(Physical.VectorPath path, Physical.Nearest n) {
        return switch (path) {
            case Physical.FlatInput x -> "flat input";
            case Physical.FlatSpace x -> "flat space " + n.vectors().def().name();
            case Physical.IndexSearch x -> x.label()
                    + (x.want() == n.k() ? "" : " over-fetch " + x.want());
        };
    }

    /** Each leg, its direction and path, appended to {@code d}; answers their summed cost, per node. */
    private static long legs(StringBuilder d, List<Physical.Leg> legs) {
        long cost = 0;
        for (int i = 0; i < legs.size(); i++) {
            Physical.Leg l = legs.get(i);
            d.append(i == 0 ? " " : ", ").append(l.label()).append(l.out() ? " out by " : " in by ")
                    .append(describe(l.path(), l.table()));
            cost += l.cost();
        }
        return cost;
    }

    /** An adjacency path, as {@code EXPLAIN} names it. */
    private static String describe(Physical.Adjacency path, Catalog.Table table) {
        return switch (path) {
            case Physical.ByColumn(String column) -> "column " + table.def().name() + "." + column;
            case Physical.ByReverseIndex(String index) -> "index " + index;
            case Physical.BySubtree x -> "subtree of " + table.def().name();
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
