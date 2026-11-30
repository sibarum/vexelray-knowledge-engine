package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;

/** What the columns an expression names are: the analyser's view of the catalog, or one table for a check. */
@FunctionalInterface
public interface Scope {

    /**
     * The type of {@code source}.{@code column}; an empty source is the one row in scope.
     *
     * @throws ExprException if there is no such column
     */
    ColumnType typeOf(String source, String column);
}
