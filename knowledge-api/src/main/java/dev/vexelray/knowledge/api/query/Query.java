package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.entity.EdgeLabel;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.entity.RefColumn;

import java.util.ArrayList;
import java.util.List;

/**
 * A typed query over entities (slice 2 plan §6), built from generated metamodels: it can only name columns that
 * exist, and it builds plan IR ({@link #toRel}) and nothing else. Immutable: each method returns a new query.
 *
 * <pre>{@code
 * Result<Person> r = t.query(Query.from(Person_.TYPE)
 *         .where(Person_.age.ge(30).and(Person_.team.isNotNull()))
 *         .orderBy(Person_.name.asc())
 *         .limit(50)
 *         .fetch(Person_.team));
 * }</pre>
 *
 * <p>A query may traverse a graph (slice 3 plan §7.7): {@link #hop} along a label to the far nodes, {@link #hopIn}
 * back against it, {@link #reach} along a label from a type back to it, and {@link #distinct} to give each far node
 * once. Each traversal starts a new stage, of the far nodes' type; {@code where}, {@code with} and {@code without}
 * apply to the stage they follow, and the query's result is its last stage's entities.
 *
 * <pre>{@code
 * Result<Report> reports = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
 *         .hop(Org_.authored).distinct());
 * Result<Person> near = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
 *         .reach(Org_.knows, Rel.Direction.BOTH, 1, 3).distinct());
 * }</pre>
 *
 * <p>The last stage's entities are bound under their table's name, which is the source every metamodel column names;
 * an earlier stage is bound under a name of its own, its predicates renamed to it, so a hop from a type to the same
 * type is well formed. Ordering, limits, offsets and fetches are of the result, so they follow the last traversal.
 *
 * @param <T> the result's entity type
 */
public final class Query<T> {

    /** A traversal into a stage: along one label, a hop or a reach. */
    private record Step(String graph, String label, Rel.Direction direction, boolean reach, int min, int max) {
    }

    /** One stage: the entities of a type, how they were reached, and what it keeps of them. */
    private record Stage(EntityType<?> type, Step step, List<Expr> where, List<String> with, List<String> without,
                         boolean distinct) {

        Stage {
            where = List.copyOf(where);
            with = List.copyOf(with);
            without = List.copyOf(without);
        }

        Stage where(Expr e) {
            List<Expr> more = new ArrayList<>(where);
            more.add(e);
            return new Stage(type, step, more, with, without, distinct);
        }

        Stage with(String extension, boolean has) {
            List<String> more = new ArrayList<>(has ? with : without);
            more.add(extension);
            return has ? new Stage(type, step, where, more, without, distinct)
                    : new Stage(type, step, where, with, more, distinct);
        }

        Stage keepingEachOnce() {
            return new Stage(type, step, where, with, without, true);
        }
    }

    private final List<Stage> stages;
    private final Expr ancestor;
    private final List<Rel.SortKey> order;
    private final long limit;
    private final long offset;
    private final List<Rel.FetchPath> fetch;

    private Query(List<Stage> stages, Expr ancestor, List<Rel.SortKey> order, long limit, long offset,
                  List<Rel.FetchPath> fetch) {
        this.stages = List.copyOf(stages);
        this.ancestor = ancestor;
        this.order = List.copyOf(order);
        this.limit = limit;
        this.offset = offset;
        this.fetch = List.copyOf(fetch);
    }

    /** Every entity of {@code type}. */
    public static <T> Query<T> from(EntityType<T> type) {
        return new Query<>(List.of(new Stage(type, null, List.of(), List.of(), List.of(), false)), null, List.of(), -1,
                0, List.of());
    }

    /** The result's entity type: the last stage's. */
    @SuppressWarnings("unchecked")
    public EntityType<T> type() {
        return (EntityType<T>) stages.getLast().type();
    }

    private Query<T> last(Stage replaced) {
        List<Stage> more = new ArrayList<>(stages);
        more.set(more.size() - 1, replaced);
        return new Query<>(more, ancestor, order, limit, offset, fetch);
    }

    /** Only the entities where {@code p} is true; several are and-ed. Of the current stage. */
    public Query<T> where(Predicate p) {
        return last(stages.getLast().where(p.expr()));
    }

    /**
     * Only the entities that have the extension; its columns ({@code Flagged_.reason}) may then be filtered and
     * sorted on. A merge on the shared key (slice 2 plan §7.9).
     */
    public Query<T> with(ExtensionType<?, T> extension) {
        return last(stages.getLast().with(extension.table().name(), true));
    }

    /** Only the entities that do not have the extension. */
    public Query<T> without(ExtensionType<?, T> extension) {
        return last(stages.getLast().with(extension.table().name(), false));
    }

    /**
     * Only the entities in the subtree under {@code ancestor}: one range scan (architecture.md §3.3). Of the query's
     * start, before any traversal.
     */
    public Query<T> under(Ref<?> ancestor) {
        if (stages.size() > 1) {
            throw new IllegalStateException("under is for the query's start, before any traversal");
        }
        return new Query<>(stages, new Expr.Lit(ColumnType.ID, ancestor.id()), order, limit, offset, fetch);
    }

    /** In this order; later keys break ties of earlier ones. */
    public Query<T> orderBy(Rel.SortKey... keys) {
        List<Rel.SortKey> more = new ArrayList<>(order);
        more.addAll(List.of(keys));
        return new Query<>(stages, ancestor, more, limit, offset, fetch);
    }

    /** At most {@code count} entities. */
    public Query<T> limit(long count) {
        return new Query<>(stages, ancestor, order, count, offset, fetch);
    }

    /** Skipping the first {@code count}. */
    public Query<T> offset(long count) {
        return new Query<>(stages, ancestor, order, limit, count, fetch);
    }

    /**
     * Loads the entities a path of references reaches with the result: {@code fetch(Person_.team)}, or
     * {@code fetch(Order_.customer, Customer_.region)} for a path. {@link Result#resolve} then gives them.
     */
    public Query<T> fetch(RefColumn<T, ?> first, RefColumn<?, ?>... then) {
        List<String> path = new ArrayList<>();
        path.add(first.name());
        for (RefColumn<?, ?> r : then) {
            path.add(r.name());
        }
        List<Rel.FetchPath> more = new ArrayList<>(fetch);
        more.add(new Rel.FetchPath(type().table().name(), path));
        return new Query<>(stages, ancestor, order, limit, offset, more);
    }

    // ---- traversals ----

    private <B> Query<B> then(EntityType<B> type, Step step) {
        if (!order.isEmpty() || limit >= 0 || offset > 0 || !fetch.isEmpty()) {
            throw new IllegalStateException("order, limit, offset and fetch are of the result: traverse first");
        }
        List<Stage> more = new ArrayList<>(stages);
        more.add(new Stage(type, step, List.of(), List.of(), List.of(), false));
        return new Query<>(more, ancestor, order, limit, offset, fetch);
    }

    private static String graph(EdgeLabel<?, ?> label) {
        return label.graph().graph().name();
    }

    /** One hop out along {@code label}: the entities each edge leads to, once per edge. */
    public <B> Query<B> hop(EdgeLabel<T, B> label) {
        return then(label.target(), new Step(graph(label), label.label(), Rel.Direction.OUT, false, 0, 0));
    }

    /** One hop in against {@code label}: the entities each edge leads from, once per edge. */
    public <A> Query<A> hopIn(EdgeLabel<A, T> label) {
        return then(label.source(), new Step(graph(label), label.label(), Rel.Direction.IN, false, 0, 0));
    }

    /** One hop along a label from this type back to it, in {@code direction}; both ways counts a self-loop once. */
    public Query<T> hop(EdgeLabel<T, T> label, Rel.Direction direction) {
        return then(type(), new Step(graph(label), label.label(), direction, false, 0, 0));
    }

    /**
     * The entities reached along {@code label} in {@code direction}, breadth first, at a depth from {@code min} to
     * {@code max} ({@code 0 <= min <= max <= 64}; depth 0 is the start), each once per start at its shortest depth.
     */
    public Query<T> reach(EdgeLabel<T, T> label, Rel.Direction direction, int min, int max) {
        if (min < 0 || max < min || max > Rel.MAX_REACH) {
            throw new IllegalArgumentException("a reach from depth " + min + " to " + max);
        }
        return then(type(), new Step(graph(label), label.label(), direction, true, min, max));
    }

    /** Each entity of the current stage once, the first time it comes (slice 3 plan §4). */
    public Query<T> distinct() {
        return last(stages.getLast().keepingEachOnce());
    }

    // ---- the IR ----

    /** The name stage {@code i} is bound under: the last its table's, every other one of its own. */
    private String binding(int i) {
        String table = stages.get(i).type().table().name();
        return i == stages.size() - 1 ? table : "hop" + i + "_" + table;
    }

    /** The query as plan IR. */
    public Rel toRel() {
        Rel rel = null;
        for (int i = 0; i < stages.size(); i++) {
            Stage st = stages.get(i);
            String table = st.type().table().name();
            String as = binding(i);
            if (i == 0) {
                rel = ancestor == null ? new Rel.Scan(table, as) : new Rel.Under(table, as, ancestor);
            } else {
                Step s = st.step();
                String from = binding(i - 1);
                rel = s.reach()
                        ? new Rel.Reach(rel, from, s.graph(), List.of(s.label()), s.direction(), s.min(), s.max(), as,
                                null)
                        : new Rel.Expand(rel, from, s.graph(), List.of(s.label()), s.direction(), null, as,
                                Rel.JoinKind.INNER);
            }
            for (String x : st.with()) {
                rel = new Rel.With(rel, as, x, x);
            }
            for (String x : st.without()) {
                rel = new Rel.Without(rel, as, x);
            }
            if (!st.where().isEmpty()) {
                Expr p = st.where().size() == 1 ? st.where().getFirst() : new Expr.And(st.where());
                rel = new Rel.Filter(rel, table.equals(as) ? p : rename(p, table, as));
            }
            if (st.distinct()) {
                rel = new Rel.Distinct(rel, List.of(new Expr.Col(as, "id")));
            }
        }
        if (!order.isEmpty()) {
            rel = new Rel.Sort(rel, order);
        }
        if (limit >= 0 || offset > 0) {
            rel = new Rel.Limit(rel, limit >= 0 ? limit : Long.MAX_VALUE, offset);
        }
        if (!fetch.isEmpty()) {
            rel = new Rel.Fetch(rel, fetch);
        }
        return rel;
    }

    /** {@code e} with every column of source {@code from} naming source {@code to} instead. */
    static Expr rename(Expr e, String from, String to) {
        return switch (e) {
            case Expr.Col(String source, String column) -> source.equals(from) ? new Expr.Col(to, column) : e;
            case Expr.Lit l -> l;
            case Expr.Cmp(Expr.CmpOp op, Expr l, Expr r) -> new Expr.Cmp(op, rename(l, from, to), rename(r, from, to));
            case Expr.And(List<Expr> ops) -> new Expr.And(ops.stream().map(o -> rename(o, from, to)).toList());
            case Expr.Or(List<Expr> ops) -> new Expr.Or(ops.stream().map(o -> rename(o, from, to)).toList());
            case Expr.Not(Expr o) -> new Expr.Not(rename(o, from, to));
            case Expr.IsNull(Expr o) -> new Expr.IsNull(rename(o, from, to));
            case Expr.Arith(Expr.ArithOp op, Expr l, Expr r) ->
                    new Expr.Arith(op, rename(l, from, to), rename(r, from, to));
            case Expr.Neg(Expr o) -> new Expr.Neg(rename(o, from, to));
            case Expr.Cast(Expr o, ColumnType t) -> new Expr.Cast(rename(o, from, to), t);
            case Expr.StartsWith(Expr a, Expr b) -> new Expr.StartsWith(rename(a, from, to), rename(b, from, to));
            case Expr.In(Expr v, List<Expr> options) ->
                    new Expr.In(rename(v, from, to), options.stream().map(o -> rename(o, from, to)).toList());
            case Expr.JsonPath(Expr json, List<Expr.Step> path, ColumnType as) ->
                    new Expr.JsonPath(rename(json, from, to), path, as);
        };
    }
}
