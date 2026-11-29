package dev.vexelray.knowledge.api;

/** A scan's position over rows. Not thread-safe. */
public interface RowCursor extends AutoCloseable {

    /** Moves to the next row; {@code false} at the end. */
    boolean next();

    /** The current row's entity ID. */
    Id id();

    /** The current row. */
    Row row();

    @Override
    void close();
}
