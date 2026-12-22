package dev.vexelray.knowledge.txn;

/**
 * Told when work is queued for a step (slice R plan §6.1, R-5): the work stays where it is queued, and the queueing
 * call names the step that will do it. A driver that steps only when told, as a {@code vexelray-runtime} daemon
 * does, supplies one; a driver that polls may give {@link #NONE}.
 *
 * <p>A wake too early does no harm: the step answers that it had no work. A wake missed strands work, so every
 * queueing path calls this after queueing, and a shard wakes each step once as it opens, for the work recovery
 * left. Calls come from any thread, sometimes under the shard's locks: an implementation must not block and must not
 * call back into the shard.
 */
@FunctionalInterface
public interface Wakeup {

    /** Ignores every wake: for drivers that poll. */
    Wakeup NONE = step -> { };

    /**
     * Work was queued for the step named {@code step}, one of {@link Step#SEQUENCER}, {@link Step#FLUSHER},
     * {@link Step#COMPACTOR}, {@link Step#BUILDER}, {@link Step#VECTORS} and {@link Step#COVERAGE}.
     */
    void wake(String step);
}
