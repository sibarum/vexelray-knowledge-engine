package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.query.Expr;

/** The values of the columns an expression names, for one row: what {@link Compiled#eval} reads. */
@FunctionalInterface
public interface Bindings {

    /** The value of {@code source}.{@code column}, or {@code null}; an empty source is the one row in scope. */
    Object valueOf(String source, String column);

    /**
     * The value of a similarity for this row (slice 4 plan §7.7): a {@code float8} score, or {@code null} when the
     * source has no vector in the space or no score in the mode. Only the executor's rows have vectors.
     */
    default Object similarity(Expr.Similarity s) {
        throw new IllegalStateException("no vectors to score here: " + IrText.print(s));
    }
}
