package dev.vexelray.knowledge.api;

import java.util.Objects;

/**
 * One write of a micro-commit ({@link CommitStream}): row {@code id} of {@code table} written whole, whether or not it
 * exists, as {@link Txn#update} writes it; or, where {@code row} is null, deleted, as {@link Txn#delete} deletes it.
 * A new row takes its ID from {@link CommitStream#newId}.
 *
 * @param table the table written
 * @param id    the row's ID; for an extension's table, its base's
 * @param row   the row as it is to be, or {@code null} to delete it
 */
public record Write(String table, Id id, Row row) {

    public Write {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(id, "id");
    }

    /** Writes row {@code id} of {@code table} as {@code row}, whether or not it exists. */
    public static Write put(String table, Id id, Row row) {
        return new Write(table, id, Objects.requireNonNull(row, "row"));
    }

    /** Deletes row {@code id} of {@code table}. */
    public static Write delete(String table, Id id) {
        return new Write(table, id, null);
    }

    /** Whether it deletes its row. */
    public boolean deletes() {
        return row == null;
    }
}
