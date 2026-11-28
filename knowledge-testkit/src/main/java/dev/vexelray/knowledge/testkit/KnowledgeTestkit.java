package dev.vexelray.knowledge.testkit;

/**
 * Names the {@code knowledge-testkit} module. The architecture guards find the module's compiled classes through it, so
 * every module has at least one class from the first step on.
 */
public final class KnowledgeTestkit {

    /** The module's artifact id. */
    public static final String MODULE = "knowledge-testkit";

    private KnowledgeTestkit() {
    }
}
