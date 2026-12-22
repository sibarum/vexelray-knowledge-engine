package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Extension;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.entity.Space;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.query.Result;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.Vec;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction (architecture.md §6). Reads see one snapshot ({@link Isolation#SNAPSHOT}) or a fresh one per
 * statement ({@link Isolation#READ_COMMITTED}), plus the transaction's own writes. Writes are buffered and sent at
 * commit; a write-write conflict with a commit after the snapshot refuses the whole transaction. Not thread-safe.
 *
 * <p>A write call that throws leaves the transaction as it was before the call. One to a row that a priority
 * transaction has claimed (architecture.md §7.3) throws {@link WriteRefused}: retrying helps only once that one has
 * ended.
 *
 * <p>Closing a transaction that has not committed abandons it: nothing it wrote is kept.
 */
public interface Txn extends AutoCloseable {

    /** The snapshot it reads at; under {@code READ_COMMITTED}, the latest statement's. */
    Timestamp snapshot();

    /**
     * Inserts a row and answers its new entity ID, allocated now, before commit. An abort leaves a gap.
     *
     * <p><b>Over a link</b> (slice 5 plan C-11), the ID comes from a block the client holds, and the insert does not
     * wait for the server, so inserts one after another cost one round trip, not one each. What the client can check,
     * the row's types and {@code NOT NULL}, throws here as in process. What only the server can, such as a reference's
     * target, throws from the transaction's next call instead, naming the insert, before that call is made; a commit
     * waits for every insert's answer first, so it never commits without a row the caller thinks it wrote.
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
     * entities that refer to each other. Over a link it comes from the client's block, as an insert's does.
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

    // ---- hierarchies and extensions (slice 2 plan §7.6) ----

    /**
     * Moves an entity of a hierarchical type, and its whole subtree, under {@code newParent}: every row is deleted and
     * written again under its new storage key. IDs do not change, and neither do references into the subtree.
     *
     * @throws EngineException if the type has no parent, either entity does not exist, or the new parent is not of
     *                         the parent's type
     */
    void reparent(Ref<?> ref, Ref<?> newParent);

    /**
     * The entities of {@code type} in the subtree under {@code ancestor}, in storage-key order: one range scan.
     *
     * @throws EngineException if {@code type} does not descend from the ancestor's type
     */
    <T> java.util.List<T> under(Ref<?> ancestor, EntityType<T> type);

    /** The rows of {@code table} in the subtree under the entity {@code ancestor}, in storage-key order. */
    RowCursor scanUnder(String table, Id ancestor);

    /**
     * Gives the entity {@code base} the extension, replacing one of the same type it has. The base must exist when
     * the transaction commits.
     */
    <B, X extends Extension<B>> void promote(Ref<B> base, X extension);

    /** The entity's extension of {@code type}, if it has been promoted to it. */
    <B, X extends Extension<B>> Optional<X> extension(Ref<B> base, ExtensionType<X, B> type);

    /** Takes the extension of {@code type} away from the entity, whether or not it has it. */
    <B, X extends Extension<B>> void demote(Ref<B> base, ExtensionType<X, B> type);

    // ---- vectors (slice 4 plan §7.3) ----

    /**
     * Writes the vector of row {@code id} of {@code table} in the embedding space {@code key}, replacing the one it
     * has, with the coefficient computed by the engine and a digest of the row's sources as this transaction sees them
     * now, with the instruction. Embed after changing the sources: a synchronous space refuses a commit whose vector
     * was computed from other sources than the row commits with.
     *
     * @throws EngineException if there is no such space, it is retired or does not apply to the table, the row does
     *                         not exist, or the vector is not of the space's element type and dimensions
     */
    void embed(String table, Id id, String key, Vec vec, String instruction);

    /** {@link #embed(String, Id, String, Vec, String)} for an entity. */
    default <T> void embed(Space<T> space, Ref<T> ref, Vec vec, String instruction) {
        embed(space.entity().table().name(), ref.id(), space.key(), vec, instruction);
    }

    /**
     * Removes the vector of row {@code id} of {@code table} in the space {@code key}, whether or not it has one. A
     * synchronous space that is enforced refuses the commit unless the row is deleted in it too.
     */
    void unembed(String table, Id id, String key);

    /** {@link #unembed(String, Id, String)} for an entity. */
    default <T> void unembed(Space<T> space, Ref<T> ref) {
        unembed(space.entity().table().name(), ref.id(), space.key());
    }

    /** The vector of row {@code id} of {@code table} in the space {@code key}, with whether it is stale. */
    Optional<Embedded> vector(String table, Id id, String key);

    /** {@link #vector(String, Id, String)} for an entity. */
    default <T> Optional<Embedded> vector(Space<T> space, Ref<T> ref) {
        return vector(space.entity().table().name(), ref.id(), space.key());
    }

    /**
     * The embedding space at this transaction's snapshot: by key ({@code doc@v1}), in any state; or by base name
     * ({@code doc}), the base's default version, if it has one.
     */
    Optional<EmbeddingDef> embedding(String name);

    // ---- queries (slice 2 plan §6, §7.9) ----

    /**
     * Runs a query given as plan IR, at this transaction's snapshot with its own writes, as one statement. The engine
     * analyses it against the catalog at that snapshot and trusts nothing in it.
     *
     * @throws EngineException if it does not analyse: a name that does not exist, an expression that does not type
     */
    default QueryResult query(Rel query) {
        throw new EngineException("this transaction cannot run queries");
    }

    /** Runs a typed query, giving its entities and those it fetched. */
    default <T> Result<T> query(Query<T> query) {
        throw new EngineException("this transaction cannot run queries");
    }

    /** The physical plan the engine would run for {@code query}, as data, without running it. */
    default Plan explain(Rel query) {
        throw new EngineException("this transaction cannot plan queries");
    }

    /**
     * Commits, waiting until the outcome is durable. A transaction commits at most once.
     *
     * <p><b>Over a link</b> (slice 5 plan C-6), two things differ from the engine in process. A transaction whose link
     * was lost before its commit was sent fails with {@code link lost}, and nothing of it is applied. A commit whose
     * outcome the link lost is settled by its idempotency key once the link is back: it answers the first outcome, or
     * fails as {@code not applied}, which it then never will be. One sent too long before to settle fails as unknown.
     */
    Outcome commit(CommitOptions options);

    /** Commits without waiting; the outcome arrives durable, as with {@link #commit}. */
    CompletableFuture<Outcome> commitAsync(CommitOptions options);

    @Override
    void close();
}
