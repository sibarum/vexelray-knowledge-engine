package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.Vec;

import java.util.Objects;

/**
 * One write of a micro-commit ({@link CommitStream}): row {@code id} of {@code table} written whole, whether or not it
 * exists, as {@link Txn#update} writes it; or its vector in one embedding version, if its sources are still those the
 * vector was computed from; or, where both are null, the row deleted, as {@link Txn#delete} deletes it.
 * A new row takes its ID from {@link CommitStream#newId}.
 *
 * @param table  the table written
 * @param id     the row's ID; for an extension's table, its base's
 * @param row    the row as it is to be, or {@code null}
 * @param vector the row's vector, or {@code null}
 */
public record Write(String table, Id id, Row row, Vector vector) {

    /**
     * A vector for an entity, on the condition that its sources have not changed.
     *
     * @param space       the embedding version's key
     * @param vec         the vector
     * @param instruction the instruction it was computed with, or {@code null}
     * @param token       {@link EmbedWork#token} of the work it answers
     */
    public record Vector(String space, Vec vec, String instruction, long token) {

        public Vector {
            Objects.requireNonNull(space, "space");
            Objects.requireNonNull(vec, "vec");
        }
    }

    public Write {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(id, "id");
        if (row != null && vector != null) {
            throw new IllegalArgumentException("a write is of a row or of its vector, not both");
        }
    }

    /** Writes row {@code id} of {@code table} as {@code row}, whether or not it exists. */
    public static Write put(String table, Id id, Row row) {
        return new Write(table, id, Objects.requireNonNull(row, "row"), null);
    }

    /** Deletes row {@code id} of {@code table}. */
    public static Write delete(String table, Id id) {
        return new Write(table, id, null, null);
    }

    /**
     * Writes the vector of row {@code id} of {@code table} in {@code space}, if the row's sources are still those
     * {@code token} stands for. If they have changed, or the row is gone, the commit ends as {@link Outcome.Stale}; if
     * they change between that check and the commit, as {@link Outcome.Conflict}. Either way the entity is handed out
     * again by {@link Engine#take}, so the sender need do nothing.
     */
    public static Write embed(String table, Id id, String space, Vec vec, String instruction, long token) {
        return new Write(table, id, null, new Vector(space, vec, instruction, token));
    }

    /** {@link #embed(String, Id, String, Vec, String, long)}: the vector that {@code work} asked for. */
    public static Write embed(EmbedWork work, String space, Vec vec, String instruction) {
        return embed(work.table(), work.id(), space, vec, instruction, work.token());
    }

    /** Whether it deletes its row. */
    public boolean deletes() {
        return row == null && vector == null;
    }
}
