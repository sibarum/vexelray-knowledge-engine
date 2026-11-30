package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Ref;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction (architecture.md §6). Reads see one snapshot ({@link Isolation#SNAPSHOT}) or a fresh one per
 * statement ({@link Isolation#READ_COMMITTED}), plus the transaction's own writes. Writes are buffered and sent at
 * commit; a write-write conflict with a commit after the snapshot refuses the whole transaction. Not thread-safe.
 *
 * <p>Closing a transaction that has not committed abandons it: nothing it wrote is kept.
 */
public interface Txn extends AutoCloseable {

    /** The snapshot it reads at; under {@code READ_COMMITTED}, the latest statement's. */
    Timestamp snapshot();

    /**
     * Inserts a row and answers its new entity ID, allocated now, before commit. An abort leaves a gap.
     *
     * @throws EngineException if the table does not exist or the row does not fit it
     */
    Id insert(String table, Row row);

    /** Writes the row with this ID, whether or not it exists. */
    void update(String table, Id id, Row row);

    /** Deletes the row with this ID, whether or not it exists. */
    void delete(String table, Id id);

    /** The row with this ID, as of the snapshot and this transaction's writes. */
    Optional<Row> get(String table, Id id);

    /** Every row of the table, in ID order, as of the snapshot and this transaction's writes. Close the cursor. */
    RowCursor scan(String table);

    /**
     * The rows whose entries in the secondary index named {@code index} fall in {@code range}, in index order (rows
     * with equal values in ID order), as of the snapshot and this transaction's writes. Exact: every row returned has
     * the indexed values the range asks for, at the snapshot. Close the cursor.
     *
     * @throws EngineException if there is no such index, or the range does not fit it
     */
    RowCursor scanIndex(String index, KeyRange range);

    // ---- entities (slice 2 plan §6): the types must be registered with Engine.register ----

    /**
     * A new ID for an entity of {@code type}, allocated now, before anything is written, so a transaction can create
     * entities that refer to each other.
     *
     * @throws EngineException if the type is not registered
     */
    <T> Ref<T> newRef(EntityType<T> type);

    /**
     * Writes the entity under its {@link dev.vexelray.knowledge.api.entity.Id @Id}, whether or not it exists. Its
     * references are checked at commit: each must name an entity that exists then, or the commit is refused.
     *
     * @throws EngineException if its type is not registered, or it does not fit its table
     */
    <T> void put(T entity);

    /** The entity a reference names, as of the snapshot and this transaction's writes. */
    <T> Optional<T> get(Ref<T> ref);

    /** Deletes the entity a reference names, following the delete rules of the references to it. */
    void delete(Ref<?> ref);

    /** Commits, waiting until the outcome is durable. A transaction commits at most once. */
    Outcome commit(CommitOptions options);

    /** Commits without waiting; the outcome arrives durable, as with {@link #commit}. */
    CompletableFuture<Outcome> commitAsync(CommitOptions options);

    @Override
    void close();
}
