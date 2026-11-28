package dev.vexelray.knowledge.storage;

/**
 * Names the {@code knowledge-storage} module. The architecture guards find the module's compiled classes through it, so
 * every module has at least one class from the first step on.
 */
public final class KnowledgeStorage {

    /** The module's artifact id. */
    public static final String MODULE = "knowledge-storage";

    private KnowledgeStorage() {
    }
}
