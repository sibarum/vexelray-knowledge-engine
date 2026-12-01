package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Predicate;
import dev.vexelray.knowledge.api.query.Rel;

/**
 * An entity's similarity score in an embedding space, for {@code orderBy} and {@code where} (slice 4 plan §7.8):
 * {@code DocV1_.SPACE.similarity(ScoreMode.COSINE, q).desc()}. {@code null} for an entity with no vector there.
 *
 * @param <E> the entity type it scores
 */
public record Score<E>(Expr.Similarity expr) {

    /** Ascending: nulls first, then the lowest; for a distance, the nearest first. */
    public Rel.SortKey asc() {
        return new Rel.SortKey(expr, false);
    }

    /** Descending: the highest first, nulls last; for a similarity, the nearest first. */
    public Rel.SortKey desc() {
        return new Rel.SortKey(expr, true);
    }

    public Predicate gt(double v) {
        return cmp(Expr.CmpOp.GT, v);
    }

    public Predicate ge(double v) {
        return cmp(Expr.CmpOp.GE, v);
    }

    public Predicate lt(double v) {
        return cmp(Expr.CmpOp.LT, v);
    }

    public Predicate le(double v) {
        return cmp(Expr.CmpOp.LE, v);
    }

    /** Whether the entity has a score: a vector in the space, and one the mode can score. */
    public Predicate isNotNull() {
        return new Predicate(new Expr.Not(new Expr.IsNull(expr)));
    }

    private Predicate cmp(Expr.CmpOp op, double v) {
        return new Predicate(new Expr.Cmp(op, expr, new Expr.Lit(ColumnType.FLOAT8, v)));
    }
}
