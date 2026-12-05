package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.time.Entropy;

import java.util.List;

/**
 * A kind of vector index (architecture.md §10, §17 Q25). Never discovered: the shard is given its plugins in code
 * ({@link VectorIndexPlugins}); under {@code vexelray-runtime} they will be an {@code All<VectorIndexPlugin>}.
 *
 * <p>A plugin is trusted to be deterministic, as everything in the engine is: the same declaration, entropy and
 * sequence of changes build the same index. It is not trusted for correctness (see {@link NearestIndex}).
 */
public interface VectorIndexPlugin {

    /** Its kind, as declarations name it. */
    String kind();

    /** What is wrong with {@code index} on {@code space}; empty if nothing. Checked when the space is registered. */
    List<String> validate(EmbeddingDef space, EmbeddingDef.VectorIndex index);

    /** How many entities a search wanting {@code want} looks for: its beam, at least {@code want}. */
    int beam(EmbeddingDef.VectorIndex index, long want);

    /** The planner's estimate of a search wanting {@code want}, on the scale of a table scan at 1,000. */
    long cost(EmbeddingDef.VectorIndex index, long want);

    /** How {@code EXPLAIN} and the audit name a search with beam {@code beam}: {@code hnsw cosine ef 128}. */
    default String describe(EmbeddingDef.VectorIndex index, int beam) {
        return kind() + " " + index.metric().text() + " beam " + beam;
    }

    /** An empty index of {@code space}'s vectors as {@code index} declares it, its randomness from {@code entropy}. */
    NearestIndex create(EmbeddingDef space, EmbeddingDef.VectorIndex index, Entropy entropy);

    /**
     * An index read back from what its {@link NearestIndex#save} wrote, for {@code index} on {@code space}, its
     * randomness from now on from {@code entropy}. The engine rebuilds from the rows if this throws.
     *
     * @throws java.io.IOException if the bytes are damaged, of another format, or of another declaration; always, for
     *                             a kind that keeps no file
     */
    default NearestIndex read(EmbeddingDef space, EmbeddingDef.VectorIndex index, Entropy entropy,
                              java.io.DataInput in) throws java.io.IOException {
        throw new java.io.IOException(kind() + " indexes keep no file");
    }
}
