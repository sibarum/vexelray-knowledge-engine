package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;

/** What the columns an expression names are: the analyser's view of the catalog, or one table for a check. */
@FunctionalInterface
public interface Scope {

    /**
     * The type of {@code source}.{@code column}; an empty source is the one row in scope.
     *
     * @throws ExprException if there is no such column
     */
    ColumnType typeOf(String source, String column);

    /**
     * Checks a similarity against the embedding spaces in scope (slice 4 plan §7.7): its space, source and query
     * vector. A scope with no spaces, as a check constraint's, refuses it.
     *
     * @throws ExprException if it does not analyse
     */
    default void similarity(Expr.Similarity s) {
        throw new ExprException("a similarity needs embedding spaces, and there are none here: " + IrText.print(s));
    }
}
