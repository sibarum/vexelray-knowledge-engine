package dev.vexelray.knowledge.api;

/**
 * A check constraint (slice 2 plan §7.5): a boolean expression over the columns of one row, in the plan IR's text
 * form, such as {@code (>= age 18)}. A row may be stored only if it is not false; {@code null} passes, as in SQL. The
 * engine parses and types it when the table is created or registered, and stores it as IR.
 *
 * @param name the constraint's name, unique in its table
 * @param expr the expression, in the IR's text form
 */
public record CheckDef(String name, String expr) {

    public CheckDef {
        Names.check("check", name);
        if (expr == null || expr.isBlank()) {
            throw new IllegalArgumentException("check " + name + " has no expression");
        }
    }
}
