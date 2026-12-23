package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.entity.Schema;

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
     * Registers entity types (slice 2 plan §7.3), in one schema transaction: creates the table of each new type,
     * applies each compatible change to an existing one (a new {@code @Nullable} component, index, reference column or
     * check), and from then on lets transactions read and write the types. Registering the same types again is
     * harmless. Registration lasts until the engine closes; the tables last.
     *
     * @return how it ended: committed (or nothing to change), a conflict with a concurrent write or schema change,
     *         or a constraint violated by the rows already stored (a new unique index or check they break)
     * @throws EngineException if a change is incompatible, naming each difference; nothing is applied
     */
    Outcome register(Schema schema);

    /**
     * Uses entity types registered already, by another session or role, without registering them: nothing in the
     * store changes, so no ownership is needed (M6, A-22). For a role that may read and write the types' tables but
     * not change them, as an application's limited role is. Each table is checked as it is used: one that is absent,
     * or that the role may not see, is refused then, and a row that does not fit its table is refused as it is written.
     */
    void use(Schema schema);

    /**
     * Registers definitions as data (slice 5 plan C-13): the same schema transaction as {@link #register(Schema)},
     * with the same checks and outcomes, but with no codecs, so it creates and changes tables, graphs and spaces and
     * lets no entity type be read or written through this engine. What a server runs for a client, which keeps the
     * codecs; {@code register(schema)} is {@code register(Definitions.of(schema))} with the codecs kept.
     *
     * @throws EngineException if a change is incompatible, naming each difference; nothing is applied
     */
    Outcome register(Definitions definitions);

    /**
     * Begins a transaction. A priority transaction ({@link TxnOptions#withPriority}) needs {@code COMMIT_PRIORITY}, and
     * is refused if too many are open or it claims more than its budget.
     *
     * @throws WriteRefused    if another priority transaction has claimed part of what this one asks to claim
     * @throws EngineException if a trusted snapshot lies outside {@code [now − X, now + max_offset]}
     */
    Txn begin(TxnOptions options);

    /**
     * Runs {@code work} in a transaction and commits it, and does so again from the beginning if it could not commit for
     * a reason that may pass: a conflict, another's claim, its deadline, a session the server lost, or a change of
     * leader. It waits a little before each, longer each time, until {@link RunOptions#within} is over.
     *
     * <p>It never runs one again that may have committed: if a commit's answer is lost it finds out how that ended, and
     * throws {@link OutcomeUnknown} if it cannot. So the writes of {@code work} are applied once if this returns, and
     * not at all if it throws anything else.
     *
     * <p>{@code work} may be run several times, so what it does outside the engine must bear that. It neither commits nor
     * closes its transaction. What it throws ends it, uncommitted, and is thrown from here, unless it is a refusal of
     * the engine's that may pass.
     *
     * <pre>{@code
     * int left = engine.run(RunOptions.snapshot(), t -> {
     *     int n = (Integer) t.get("stock", id).orElseThrow().get(0);
     *     t.update("stock", id, Row.of(n - 1));
     *     return n - 1;
     * });
     * }</pre>
     *
     * @return what {@code work} returned the time it committed
     * @throws WriteRefused    if it was refused for a reason that will not pass, such as a constraint
     * @throws OutcomeUnknown  if it may or may not have been applied
     * @throws EngineException if it had not committed in time; nothing was applied
     */
    <T> T run(RunOptions options, java.util.function.Function<Txn, T> work);

    /**
     * How the commit under the idempotency key {@code key} ended. If none was decided, the key is now decided as not
     * applied: a commit under it still on its way applies nothing. For a commit whose answer was lost.
     *
     * <p>A key is remembered for a while only, 10 minutes by default, and one forgotten looks like one never used. So
     * do not settle a commit sent longer ago than that. Nor does a commit that wrote nothing leave its key.
     *
     * @return the outcome, or empty if it was not applied and never will be
     * @throws EngineException if the key is empty
     */
    Optional<Outcome> settle(byte[] key);

    /**
     * A stream of micro-commits (architecture.md §7.2): independent write sets committed without waiting for each
     * outcome. Close it when done.
     *
     * @throws EngineException if the engine is closed
     */
    CommitStream stream();

    /**
     * A changefeed of the changes committed to {@code options}' tables after its start (architecture.md §7.2). Close it
     * when done.
     *
     * @throws EngineException if a table does not exist, or the start is further back than the feed window
     */
    Changefeed feed(FeedOptions options);

    /**
     * Roles, grants and row policies (M6). In process, changes are made as {@link
     * dev.vexelray.knowledge.api.security.Role#OWNER}.
     *
     * @throws EngineException where it is not built yet: over a link, until M6's W4
     */
    dev.vexelray.knowledge.api.security.Security security();

    /** The shard's replicas, for an administrator (slice 7). */
    Replicas replicas();

    /** The table's definition now, if it exists. */
    Optional<TableDef> table(String name);

    /** The graph's definition now, if it exists. */
    Optional<GraphDef> graph(String name);

    /** The embedding space's definition now, in its state now, if it exists. */
    Optional<EmbeddingDef> embedding(String key);

    /**
     * Hands out at most {@code n} entities that lack their current vector in the asynchronous version {@code space}, the
     * longest without first (architecture.md §5.5). The caller runs its model on their sources and sends each vector back
     * with {@link Write#embed}, on a {@link #stream}. What is handed out is kept from other callers for 60 s
     * ({@code knowledge.embed.lease}), and then handed out again; at most 256 per version are out at once
     * ({@code knowledge.embed.inflight}). Empty if nothing is waiting: more may come with the next write.
     *
     * <p>It needs {@code SELECT} on the version's source columns, and {@code EMBED} or {@code UPDATE} on its tables. Under
     * row security it gives only rows the role may read; the others stay without a vector until someone who may takes them.
     *
     * @param space the version's key, such as {@code doc@v2}
     * @throws EngineException if there is no such version, it is synchronous or retired
     */
    java.util.List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String space, int n);

    /**
     * How far the asynchronous version {@code space} is filled.
     *
     * @throws EngineException as {@link #take} throws
     */
    dev.vexelray.knowledge.api.vector.CoverageInfo coverage(String space);

    @Override
    void close();
}
