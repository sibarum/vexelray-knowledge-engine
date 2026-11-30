package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Predicate;
import dev.vexelray.knowledge.api.query.Rel;

import java.util.ArrayList;
import java.util.List;

/**
 * A column of an entity type in its generated metamodel ({@code Person_.age}): what the typed query API (slice 2
 * plan §6) names columns by, so a query naming a column that does not exist does not compile. Its methods build
 * conditions and sort keys as plan IR; an enum value becomes its constant's name, as it is stored.
 *
 * @param table  the table of the entity or extension
 * @param name   the column's name
 * @param column the column's type
 * @param <E>    the entity
 * @param <V>    the component's Java type
 */
public record Column<E, V>(String table, String name, ColumnType column) {

    /** The column as an expression. */
    public Expr expr() {
        return new Expr.Col(table, name);
    }

    private Expr lit(V value) {
        return new Expr.Lit(column, value instanceof Enum<?> e ? e.name() : value);
    }

    private Predicate cmp(Expr.CmpOp op, V value) {
        return new Predicate(new Expr.Cmp(op, expr(), lit(value)));
    }

    public Predicate eq(V value) {
        return cmp(Expr.CmpOp.EQ, value);
    }

    public Predicate ne(V value) {
        return cmp(Expr.CmpOp.NE, value);
    }

    public Predicate lt(V value) {
        return cmp(Expr.CmpOp.LT, value);
    }

    public Predicate le(V value) {
        return cmp(Expr.CmpOp.LE, value);
    }

    public Predicate gt(V value) {
        return cmp(Expr.CmpOp.GT, value);
    }

    public Predicate ge(V value) {
        return cmp(Expr.CmpOp.GE, value);
    }

    @SafeVarargs
    public final Predicate in(V... values) {
        List<Expr> options = new ArrayList<>();
        for (V v : values) {
            options.add(lit(v));
        }
        return new Predicate(new Expr.In(expr(), options));
    }

    public Predicate isNull() {
        return new Predicate(new Expr.IsNull(expr()));
    }

    public Predicate isNotNull() {
        return isNull().not();
    }

    /** For a {@code text} column: the value begins with {@code prefix}. */
    public Predicate startsWith(String prefix) {
        return new Predicate(new Expr.StartsWith(expr(), new Expr.Lit(ColumnType.TEXT, prefix)));
    }

    public Rel.SortKey asc() {
        return new Rel.SortKey(expr(), false);
    }

    public Rel.SortKey desc() {
        return new Rel.SortKey(expr(), true);
    }
}
