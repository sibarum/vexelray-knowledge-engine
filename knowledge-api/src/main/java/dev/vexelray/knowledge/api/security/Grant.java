package dev.vexelray.knowledge.api.security;

import java.util.Objects;

/**
 * A grant (M6 plan A-4): {@code role} may take {@code action} on {@code table}, or on one of its columns. A grant on a
 * column is of {@link Action#SELECT} or {@link Action#UPDATE} only. Graphs, embedding spaces and indexes have no grants
 * of their own: reading through them needs {@code SELECT} on the tables they read.
 *
 * @param role   the grantee
 * @param table  the table
 * @param column the column, or {@code null} for the whole table
 * @param action what it allows
 */
public record Grant(String role, String table, String column, Action action) {

    public Grant {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(action, "action");
        if (column != null && !action.onColumns()) {
            throw new IllegalArgumentException("a grant of " + action + " is on a table, not a column");
        }
    }

    /** {@code action} on the whole of {@code table}. */
    public static Grant on(String role, Action action, String table) {
        return new Grant(role, table, null, action);
    }

    /** {@code action} on one column of {@code table}. */
    public static Grant on(String role, Action action, String table, String column) {
        return new Grant(role, table, Objects.requireNonNull(column, "column"), action);
    }

    @Override
    public String toString() {
        return action + " on " + table + (column == null ? "" : "." + column) + " to " + role;
    }
}
