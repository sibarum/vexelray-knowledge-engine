package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Predicate;
import dev.vexelray.knowledge.api.query.Rel;

/**
 * A reference column of an entity type in its generated metamodel ({@code Person_.team}). It names its target by
 * table rather than by its {@link EntityType}, so two metamodel classes referring to each other never wait on each
 * other's initialisation.
 *
 * @param table  the table of the entity or extension
 * @param name   the column's name
 * @param target the referenced entity type's table
 * @param <E>    the entity
 * @param <T>    the referenced entity
 */
public record RefColumn<E, T>(String table, String name, String target) {

    /** The column as an expression. */
    public Expr expr() {
        return new Expr.Col(table, name);
    }

    public Predicate eq(Ref<T> ref) {
        return new Predicate(new Expr.Cmp(Expr.CmpOp.EQ, expr(), new Expr.Lit(ColumnType.ID, ref.id())));
    }

    public Predicate isNull() {
        return new Predicate(new Expr.IsNull(expr()));
    }

    public Predicate isNotNull() {
        return isNull().not();
    }

    public Rel.SortKey asc() {
        return new Rel.SortKey(expr(), false);
    }

    public Rel.SortKey desc() {
        return new Rel.SortKey(expr(), true);
    }
}
