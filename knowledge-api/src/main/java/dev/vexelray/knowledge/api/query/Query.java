package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.entity.EdgeLabel;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.entity.RefColumn;
import dev.vexelray.knowledge.api.entity.Space;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;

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

    /** A ranking of a stage by similarity (slice 4 plan §7.8). */
    private record Near(String space, ScoreMode mode, Vec query, long k) {
    }

    /**
     * One stage: the entities of a type, how they were reached, and what it keeps of them: its filters, then each
     * once if asked, then its nearest {@code k} if asked, then the filters given after that, which apply to those.
     */
    private record Stage(EntityType<?> type, Step step, List<Expr> where, List<String> with, List<String> without,
                         boolean distinct, Near nearest, List<Expr> after) {

        Stage {
            where = List.copyOf(where);
            with = List.copyOf(with);
            without = List.copyOf(without);
            after = List.copyOf(after);
        }

        Stage(EntityType<?> type, Step step) {
            this(type, step, List.of(), List.of(), List.of(), false, null, List.of());
        }

        Stage where(Expr e) {
            List<Expr> more = new ArrayList<>(nearest == null ? where : after);
            more.add(e);
            return nearest == null ? new Stage(type, step, more, with, without, distinct, null, after)
                    : new Stage(type, step, where, with, without, distinct, nearest, more);
        }

        Stage with(String extension, boolean has) {
            if (nearest != null) {
                throw new IllegalStateException("with and without come before nearest");
            }
            List<String> more = new ArrayList<>(has ? with : without);
            more.add(extension);
            return has ? new Stage(type, step, where, more, without, distinct, null, after)
                    : new Stage(type, step, where, with, more, distinct, null, after);
        }

        Stage keepingEachOnce() {
            if (nearest != null) {
                throw new IllegalStateException("distinct comes before nearest");
            }
            return new Stage(type, step, where, with, without, true, null, after);
        }

        Stage ranked(Near n) {
            if (nearest != null) {
                throw new IllegalStateException("one nearest per stage");
            }
            return new Stage(type, step, where, with, without, distinct, n, after);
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
        return new Query<>(List.of(new Stage(type, null)), null, List.of(), -1, 0, List.of());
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

    /**
     * The {@code k} entities of the current stage whose vectors in {@code space} score best against {@code query} in
     * {@code mode}, best first, equal scores by ID (slice 4 plan §7.8). Predicates given before this filter the stage
     * first; predicates given after apply to the {@code k}. Entities with no vector in the space are left out. The
     * result keeps this order unless {@link #orderBy} gives another.
     */
    public Query<T> nearest(Space<T> space, Vec query, ScoreMode mode, long k) {
        if (!space.entity().equals(type())) {
            throw new IllegalArgumentException("space " + space.key() + " is over " + space.entity().table().name()
                    + ", not " + type().table().name());
        }
        return last(stages.getLast().ranked(new Near(space.key(), mode, query, k)));
    }

    // ---- traversals ----

    private <B> Query<B> then(EntityType<B> type, Step step) {
        if (!order.isEmpty() || limit >= 0 || offset > 0 || !fetch.isEmpty()) {
            throw new IllegalStateException("order, limit, offset and fetch are of the result: traverse first");
        }
        List<Stage> more = new ArrayList<>(stages);
        more.add(new Stage(type, step));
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
            if (st.nearest() != null) {
                Near n = st.nearest();
                rel = new Rel.Nearest(rel, as, n.space(), n.mode(), n.query(), n.k(), null);
                if (!st.after().isEmpty()) {
                    Expr p = st.after().size() == 1 ? st.after().getFirst() : new Expr.And(st.after());
                    rel = new Rel.Filter(rel, table.equals(as) ? p : rename(p, table, as));
                }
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
            case Expr.Similarity s ->
                    s.source().equals(from) ? new Expr.Similarity(s.mode(), s.space(), to, s.query()) : s;
        };
    }
}
