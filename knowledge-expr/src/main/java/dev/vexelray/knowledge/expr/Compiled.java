package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.query.Expr;

/**
 * An expression that typed ({@link Compiler#compile}): its result type, and how to evaluate it on a row.
 *
 * @param expr the expression
 * @param type its result type; {@link ColumnType#BOOL} for a predicate
 */
public record Compiled(Expr expr, ColumnType type, Compiler.Node node) {

    /**
     * Its value on {@code row}: a value of {@link #type()}, or {@code null}.
     *
     * @throws EvalException if a value makes it fail: overflow, division by zero, a cast that does not fit
     */
    public Object eval(Bindings row) {
        return node.eval(row);
    }

    /** As a filter reads a predicate: true only if it is true, not if it is false or unknown. */
    public boolean holds(Bindings row) {
        return Boolean.TRUE.equals(eval(row));
    }

    /** As a check constraint reads a predicate: violated only if it is false, not if it is unknown. */
    public boolean violated(Bindings row) {
        return Boolean.FALSE.equals(eval(row));
    }
}
