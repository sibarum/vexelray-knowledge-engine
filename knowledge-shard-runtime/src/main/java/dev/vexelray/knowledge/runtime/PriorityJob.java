package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.runtime.api.Job;

/**
 * Runs what a priority transaction must wait for on the runtime's job pool (slice 6 plan §6.8): its begin and its
 * writes ask the sequencer for claims and wait for the answer, which the {@link Sessions} thread, every session's,
 * must not do. A begin also counts the rows it claims.
 */
@Job
public final class PriorityJob {

    public PriorityJob() {
    }

    public PriorityRan run(RunPriority r) {
        try {
            r.work().run();
        } catch (RuntimeException e) {
            r.work().refused(Specs.refused(r.id(), e));
        }
        return new PriorityRan(r.peer(), r.id(), r.txn(), r.work());
    }
}
