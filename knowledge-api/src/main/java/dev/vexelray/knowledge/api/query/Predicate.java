package dev.vexelray.knowledge.api.query;

import java.util.List;

/**
 * A condition in a typed query (slice 2 plan §6), as {@code Person_.age.ge(30)} builds it: a boolean {@link Expr},
 * combined with {@link #and}, {@link #or} and {@link #not}. It holds only IR, never code.
 *
 * @param expr the expression
 */
public record Predicate(Expr expr) {

    public Predicate {
        Rel.nonNull(expr);
    }

    public Predicate and(Predicate other) {
        return new Predicate(new Expr.And(List.of(expr, other.expr)));
    }

    public Predicate or(Predicate other) {
        return new Predicate(new Expr.Or(List.of(expr, other.expr)));
    }

    public Predicate not() {
        return new Predicate(new Expr.Not(expr));
    }
}
