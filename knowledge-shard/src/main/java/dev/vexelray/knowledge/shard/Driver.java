package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.knowledge.txn.Wakeup;

import java.util.List;

/**
 * Calls a shard's steps (slice 1 plan §3). The engine owns no threads: tests use the testkit's {@code LocalDriver},
 * which polls the steps on plain threads, its {@code WakeDriver}, which steps on wakes as the daemons will, or
 * {@link ManualDriver}; on {@code vexelray-runtime} each step is a daemon.
 */
public interface Driver extends AutoCloseable {

    /**
     * What the shard tells when work is queued for a step (slice R plan §6.1), given to it as it opens, before
     * {@link #start}: {@link Wakeup#NONE} for a driver that polls.
     */
    default Wakeup wakeup() {
        return Wakeup.NONE;
    }

    /** Begins calling {@code steps}. */
    void start(List<Step> steps);

    /** Stops calling them and waits until none is running. */
    @Override
    void close();
}
