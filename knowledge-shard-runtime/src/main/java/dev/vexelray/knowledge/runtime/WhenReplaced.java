package dev.vexelray.knowledge.runtime;

/**
 * What is done once a copy of the leader's segments has taken the place of this replica's store. By default the process
 * ends, by {@link StoreReplaced}, and is started again. Tests that run several replicas in one process do otherwise.
 */
@FunctionalInterface
public interface WhenReplaced {

    /** The replica does nothing more after this, whether it returns or throws. */
    void replaced(String why);
}
