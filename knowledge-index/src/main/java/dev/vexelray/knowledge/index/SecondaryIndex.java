package dev.vexelray.knowledge.index;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.log.CommitRecord;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One secondary index of one table: the index SPI of architecture.md §10, as a local index maintained in the
 * writing transaction (slice 1 plan §7.6).
 *
 * <p>How §10's operations appear here:
 *
 * <ul>
 *   <li><b>apply</b> is {@link #changes}: the index entries a row change adds and removes, written in the same commit
 *       as the row, so they get its commit timestamp and a reader at any snapshot sees both or neither. A remote index
 *       (later) applies committed changes from the log instead.</li>
 *   <li><b>scan</b> is {@link #bounds} and {@link #id}: the range of entry keys a predicate covers, and the row an
 *       entry names. The transaction reads that range at its snapshot, with its own writes, as it reads rows.</li>
 *   <li><b>cost</b>, <b>watermark</b> and <b>rebuild</b> are as §10 has them.</li>
 * </ul>
 */
public interface SecondaryIndex {

    /** The index's object id in the version store. */
    int objectId();

    /** Its definition. */
    IndexDef def();

    /**
     * The entries a change to row {@code id} writes: a tombstone for the entry {@code before} had and a new entry for
     * {@code after}, when they differ. Either may be {@code null}, for an insert or a delete.
     */
    List<CommitRecord.Write> changes(Id id, Row before, Row after);

    /** What a unique index must check at commit for row {@code id} becoming {@code after}; empty if nothing. */
    Optional<UniqueCheck> uniqueCheck(Id id, Row after);

    /** The entry keys a predicate covers. */
    Bounds bounds(KeyRange range);

    /** The row an entry key names. */
    Id id(byte[] entryKey);

    /** A rough cost of scanning {@code range}, for the planner (slice 2): lower is cheaper. */
    long cost(KeyRange range);

    /** Every commit at or below this is in the index. A local index is never behind the shard's applied watermark. */
    Timestamp watermark();

    /** Every entry {@code rows} make: the index rebuilt from the row store. */
    List<CommitRecord.Write> rebuild(Iterator<Map.Entry<Id, Row>> rows);

    /**
     * A range of entry keys.
     *
     * @param from the first, inclusive
     * @param to   the end, exclusive; {@code null} for the end of the index
     */
    record Bounds(byte[] from, byte[] to) {
    }
}
