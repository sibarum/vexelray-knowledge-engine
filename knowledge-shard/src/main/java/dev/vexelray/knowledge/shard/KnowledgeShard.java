package dev.vexelray.knowledge.shard;

/**
 * Names the {@code knowledge-shard} module. The architecture guards find the module's compiled classes through it, so
 * every module has at least one class from the first step on.
 */
public final class KnowledgeShard {

    /** The module's artifact id. */
    public static final String MODULE = "knowledge-shard";

    private KnowledgeShard() {
    }
}
