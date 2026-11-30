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
}
