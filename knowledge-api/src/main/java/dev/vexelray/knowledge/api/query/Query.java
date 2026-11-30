package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.entity.RefColumn;

import java.util.ArrayList;
import java.util.List;

/**
 * A typed query over one entity type (slice 2 plan §6), built from its generated metamodel: it can only name columns
 * that exist, and it builds plan IR ({@link #toRel}) and nothing else. Immutable: each method returns a new query.
 *
 * <pre>{@code
 * Result<Person> r = t.query(Query.from(Person_.TYPE)
 *         .where(Person_.age.ge(30).and(Person_.team.isNotNull()))
 *         .orderBy(Person_.name.asc())
 *         .limit(50)
 *         .fetch(Person_.team));
 * }</pre>
 *
 * The entities are bound under their table's name, which is the source every metamodel column names.
 *
 * @param <T> the entity type
 */
public final class Query<T> {

    private final EntityType<T> type;
    private final Expr ancestor;
    private final List<Expr> where;
    private final List<Rel.SortKey> order;
    private final long limit;
    private final long offset;
    private final List<Rel.FetchPath> fetch;

    private Query(EntityType<T> type, Expr ancestor, List<Expr> where, List<Rel.SortKey> order, long limit, long offset,
                  List<Rel.FetchPath> fetch) {
        this.type = type;
        this.ancestor = ancestor;
        this.where = List.copyOf(where);
        this.order = List.copyOf(order);
        this.limit = limit;
        this.offset = offset;
        this.fetch = List.copyOf(fetch);
    }

    /** Every entity of {@code type}. */
    public static <T> Query<T> from(EntityType<T> type) {
        return new Query<>(type, null, List.of(), List.of(), -1, 0, List.of());
    }

    /** The entity type. */
    public EntityType<T> type() {
        return type;
    }

    /** Only the entities where {@code p} is true; several are and-ed. */
    public Query<T> where(Predicate p) {
        List<Expr> more = new ArrayList<>(where);
        more.add(p.expr());
        return new Query<>(type, ancestor, more, order, limit, offset, fetch);
    }

    /** Only the entities in the subtree under {@code ancestor}: one range scan (architecture.md §3.3). */
    public Query<T> under(Ref<?> ancestor) {
        return new Query<>(type, new Expr.Lit(ColumnType.ID, ancestor.id()), where, order, limit, offset, fetch);
    }

    /** In this order; later keys break ties of earlier ones. */
    public Query<T> orderBy(Rel.SortKey... keys) {
        List<Rel.SortKey> more = new ArrayList<>(order);
        more.addAll(List.of(keys));
        return new Query<>(type, ancestor, where, more, limit, offset, fetch);
    }

    /** At most {@code count} entities. */
    public Query<T> limit(long count) {
        return new Query<>(type, ancestor, where, order, count, offset, fetch);
    }

    /** Skipping the first {@code count}. */
    public Query<T> offset(long count) {
        return new Query<>(type, ancestor, where, order, limit, count, fetch);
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
        more.add(new Rel.FetchPath(source(), path));
        return new Query<>(type, ancestor, where, order, limit, offset, more);
    }

    private String source() {
        return type.table().name();
    }

    /** The query as plan IR. */
    public Rel toRel() {
        Rel rel = ancestor == null ? new Rel.Scan(source(), source()) : new Rel.Under(source(), source(), ancestor);
        if (!where.isEmpty()) {
            rel = new Rel.Filter(rel, where.size() == 1 ? where.getFirst() : new Expr.And(where));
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
}
