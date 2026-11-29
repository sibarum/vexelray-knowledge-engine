package dev.vexelray.knowledge.api;

import java.util.Optional;

/**
 * A knowledge engine: tables of rows identified by entity IDs, read and written in transactions (slice 1 plan §6).
 *
 * <pre>{@code
 * engine.ddl(Ddl.createTable(TableDef.builder("person")
 *         .column("name", ColumnType.TEXT).notNull()
 *         .column("email", ColumnType.TEXT)
 *         .build()));
 * try (Txn t = engine.begin(TxnOptions.snapshot())) {
 *     Id ada = t.insert("person", Row.of("Ada", "ada@example.org"));   // the ID is known before commit
 *     Outcome o = t.commit(CommitOptions.none());                       // blocks until durable
 * }
 * }</pre>
 */
public interface Engine extends AutoCloseable {

    /**
     * Changes the schema, in a transaction of its own: create a table, drop one, add a nullable column.
     *
     * @return how it ended; a schema change can conflict with a concurrent one
     * @throws EngineException if it is invalid: a table that exists, or does not
     */
    Outcome ddl(Ddl ddl);

    /**
     * Begins a transaction.
     *
     * @throws EngineException if a trusted snapshot lies outside {@code [now − X, now + max_offset]}
     */
    Txn begin(TxnOptions options);

    /** The table's definition now, if it exists. */
    Optional<TableDef> table(String name);

    @Override
    void close();
}
