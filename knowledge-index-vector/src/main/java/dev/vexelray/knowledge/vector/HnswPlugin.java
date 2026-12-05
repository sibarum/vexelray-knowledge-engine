package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.time.Entropy;

import java.util.List;

/** HNSW as a vector index plugin, the built-in one (slice 4 plan §7.5): {@link HnswGraph}. */
public final class HnswPlugin implements VectorIndexPlugin {

    public static final HnswPlugin INSTANCE = new HnswPlugin();

    private HnswPlugin() {
    }

    @Override
    public String kind() {
        return EmbeddingDef.Hnsw.KIND;
    }

    @Override
    public List<String> validate(EmbeddingDef space, EmbeddingDef.VectorIndex index) {
        return EmbeddingDef.Hnsw.problems(index);
    }

    /** max(2·want, {@link EmbeddingDef.Hnsw#EF_FLOOR}): ef. */
    @Override
    public int beam(EmbeddingDef.VectorIndex index, long want) {
        return EmbeddingDef.Hnsw.ef(want);
    }

    /** 4·ef + 50: a beam's worth of nodes, each a few links, against a table scan's 1,000. */
    @Override
    public long cost(EmbeddingDef.VectorIndex index, long want) {
        return 4L * beam(index, want) + 50;
    }

    @Override
    public String describe(EmbeddingDef.VectorIndex index, int beam) {
        return "hnsw " + index.metric().text() + " ef " + beam;
    }

    @Override
    public NearestIndex create(EmbeddingDef space, EmbeddingDef.VectorIndex index, Entropy entropy) {
        return new HnswGraph(index.metric(), space.dims(), EmbeddingDef.Hnsw.m(index),
                EmbeddingDef.Hnsw.efConstruction(index), entropy);
    }

    @Override
    public NearestIndex read(EmbeddingDef space, EmbeddingDef.VectorIndex index, Entropy entropy,
                             java.io.DataInput in) throws java.io.IOException {
        return HnswGraph.read(index.metric(), space.dims(), EmbeddingDef.Hnsw.m(index),
                EmbeddingDef.Hnsw.efConstruction(index), entropy, in);
    }
}
