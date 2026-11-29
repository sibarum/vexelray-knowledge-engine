package dev.vexelray.knowledge.index;

import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;

import java.util.function.Supplier;

/**
 * A kind of index (architecture.md §10). Plugins are never discovered: in slice 1 the shard names its one plugin,
 * {@link BTreeIndex#PLUGIN}, in code; under {@code vexelray-runtime} the registry becomes {@code All<IndexPlugin>}.
 */
public interface IndexPlugin {

    /** The kind's name. */
    String kind();

    /**
     * The index {@code def} of {@code table}, stored as object {@code objectId}.
     *
     * @param watermark the shard's applied watermark
     */
    SecondaryIndex create(int objectId, IndexDef def, TableDef table, Supplier<Timestamp> watermark);
}
