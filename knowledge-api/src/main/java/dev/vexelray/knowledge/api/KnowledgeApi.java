package dev.vexelray.knowledge.api;

/**
 * Names the {@code knowledge-api} module. The architecture guards find the module's compiled classes through it, so
 * every module has at least one class from the first step on.
 */
public final class KnowledgeApi {

    /** The module's artifact id. */
    public static final String MODULE = "knowledge-api";

    private KnowledgeApi() {
    }
}
