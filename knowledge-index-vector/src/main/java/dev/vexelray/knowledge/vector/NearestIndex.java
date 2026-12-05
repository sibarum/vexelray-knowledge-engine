package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.time.Entropy;

import java.util.List;
import java.util.function.Predicate;

/**
 * One vector index over one space's vectors of one entity type, for one metric: what a {@link VectorIndexPlugin}
 * creates (architecture.md §10, §17 Q25). Derived from the rows, never a source of truth.
 *
 * <p><b>It only proposes.</b> The engine re-reads every entity it answers, and that entity's vector, at the
 * snapshot, and scores them exactly in the query's mode; it scores the entities the index cannot know about yet (the
 * pending tail and the transaction's own writes) itself; and it falls back to an exact search when the answers leave
 * fewer than it needs. So an index that answers badly costs recall, never correctness.
 *
 * <p><b>Versions.</b> An entity's vector is given as versions: {@link #put} from a commit until the next put or
 * {@link #remove}. A search at snapshot S must consider only versions visible at S (from at or below S, until
 * above it), and must not offer an entity twice.
 *
 * <p>Its owner calls it under its own lock; it owns no threads and need not be thread-safe.
 */
public interface NearestIndex {

    /** One version of one entity's vector, for a bulk load. */
    record Version(Id id, Vec vec, Timestamp from) {
    }

    /**
     * What a search found.
     *
     * @param ids       accepted entities, best first by the index's own measure, at most the beam
     * @param visited   how many entries it looked at
     * @param exhausted whether it ran out of entries rather than filling its beam
     * @param unplaced  accepted entities visible at the snapshot whose vectors have no place in the index's measure (a
     *                  zero vector under {@code cosine} or {@code l2_unit}) but may have a score in another mode; the
     *                  caller scores them exactly, as it does the tail
     */
    record Found(List<Id> ids, int visited, boolean exhausted, List<Id> unplaced) {

        /** What a search found in an index that places every vector. */
        public Found(List<Id> ids, int visited, boolean exhausted) {
            this(ids, visited, exhausted, List.of());
        }
    }

    /** Fills an empty index with {@code versions}, each live. */
    void load(List<Version> versions);

    /** Entity {@code id}'s vector is {@code v} from {@code from}: its previous version, if any, ends there. */
    void put(Id id, Vec v, Timestamp from);

    /** Entity {@code id} has no vector from {@code at}. */
    void remove(Id id, Timestamp at);

    /**
     * Up to {@code beam} entities whose versions visible at {@code at} are nearest {@code query}, among those
     * {@code accept} takes, best first. {@code accept} is the engine's filter: it may read rows, so call it no more
     * than needed.
     */
    Found search(Vec query, int beam, Timestamp at, Predicate<Id> accept);

    /** Whether it should be rebuilt, no snapshot below {@code horizon} being possible. */
    boolean needsRebuild(Timestamp horizon);

    /** A new index holding what a snapshot at or above {@code horizon} may read. */
    NearestIndex rebuilt(Timestamp horizon, Entropy entropy);

    /**
     * Writes the index in its own versioned format, for its plugin's {@link VectorIndexPlugin#read} to read back
     * (slice 4 plan §7.5); answers false, writing nothing, if this kind keeps no file and is rebuilt from the rows on
     * every open. The engine frames, checksums and switches the file.
     */
    default boolean save(java.io.DataOutput out) throws java.io.IOException {
        return false;
    }
}
