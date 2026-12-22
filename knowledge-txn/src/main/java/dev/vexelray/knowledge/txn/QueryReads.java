package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.index.SecondaryIndex;

import java.util.List;
import java.util.Map;

/**
 * One statement's reads of a transaction, for the query executor (slice 2 plan §7.9): every read at the same snapshot,
 * with the transaction's own writes, recorded in its read set and the timestamp cache like any read. Under
 * {@code READ_COMMITTED} the statement's snapshot is fresh; within it, it never moves. Rows are in their tables'
 * stored column order.
 */
public interface QueryReads {

    /** The statement's snapshot. */
    Timestamp at();

    /** The catalog at the snapshot. */
    Catalog.Schema schema();

    /** The indexes of {@code t}, in {@link dev.vexelray.knowledge.api.TableDef#allIndexes} order. */
    List<SecondaryIndex> indexes(Catalog.Table t);

    /** Every row of {@code t}, in storage-key order. */
    List<Map.Entry<Id, Row>> scan(Catalog.Table t);

    /**
     * The rows of {@code t} whose entries in its public index {@code index} fall in {@code range}, in index order.
     *
     * @throws dev.vexelray.knowledge.api.EngineException if the index is being built
     */
    List<Map.Entry<Id, Row>> scanIndex(Catalog.Table t, String index, KeyRange range);

    /** Row {@code id} of {@code t}; {@code null} if none. */
    Row get(Catalog.Table t, Id id);

    /** The rows of {@code t} in the subtree under the entity {@code ancestor}, in storage-key order. */
    List<Map.Entry<Id, Row>> under(Catalog.Table t, Id ancestor);

    /**
     * Row {@code id} of {@code t} as an entity of the type registered for {@code t}.
     *
     * @throws dev.vexelray.knowledge.api.EngineException if none is registered
     */
    Object entity(Catalog.Table t, Id id, Row stored);

    /**
     * A search of the {@code metric} vector index over the vector table {@code vectors} at the statement's snapshot
     * (slice 4 plan §7.5): up to {@code beam} entities {@code accept} takes, best first by the index, and the tail to
     * score flat, which includes the entities whose vectors this transaction wrote. Null if no index can answer at
     * the snapshot.
     */
    default VectorIndexes.Hits vectorSearch(Catalog.Table vectors, dev.vexelray.knowledge.api.vector.ScoreMode metric,
                                            dev.vexelray.knowledge.api.vector.Vec query, int beam,
                                            java.util.function.Predicate<Id> accept) {
        return null;
    }

    /**
     * The timestamp the asynchronous version {@code space} is known to be covered to at the statement's snapshot: an
     * entity without its current vector there was changed after it. {@link Timestamp#ZERO} if nothing is known, and
     * {@code null} for a version whose coverage is not followed.
     */
    default Timestamp covered(dev.vexelray.knowledge.api.EmbeddingDef space) {
        return null;
    }

    /** The digest a vector of {@code space} has if it is of {@code row}'s sources, an entity of {@code entity}. */
    static long digest(dev.vexelray.knowledge.api.EmbeddingDef space, dev.vexelray.knowledge.api.TableDef entity, Row row,
                       String instruction) {
        return Vectors.digest(space, entity, row, instruction);
    }

    /**
     * What the statement's role may do at its snapshot, which the planner checks each name and column against (M6
     * plan §6.4); {@code null} for {@code $owner}, which may do everything.
     */
    default Access access() {
        return null;
    }

    /** The vector index plugins the planner may use (architecture.md §10). */
    default dev.vexelray.knowledge.vector.VectorIndexPlugins vectorPlugins() {
        return dev.vexelray.knowledge.vector.VectorIndexPlugins.builtIn();
    }
}
