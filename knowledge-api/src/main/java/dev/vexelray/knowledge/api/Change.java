package dev.vexelray.knowledge.api;

import java.util.Objects;

/**
 * One row's change in a changefeed ({@link Changefeed}): row {@code id} of {@code table} as a commit left it, or, where
 * {@code row} is null, deleted by it.
 *
 * @param table the table
 * @param id    the row's ID
 * @param row   the row after the commit, or {@code null} where it was deleted
 */
public record Change(String table, Id id, Row row) {

    public Change {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(id, "id");
    }

    /** Whether the commit deleted the row. */
    public boolean deleted() {
        return row == null;
    }
}
