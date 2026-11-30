package dev.vexelray.knowledge.expr;

/** The values of the columns an expression names, for one row: what {@link Compiled#eval} reads. */
@FunctionalInterface
public interface Bindings {

    /** The value of {@code source}.{@code column}, or {@code null}; an empty source is the one row in scope. */
    Object valueOf(String source, String column);
}
