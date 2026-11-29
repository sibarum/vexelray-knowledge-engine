package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.txn.Step;

import java.util.List;

/**
 * Calls a shard's steps (slice 1 plan §3). The engine owns no threads: tests use the testkit's {@code LocalDriver},
 * which steps on plain threads, or {@link ManualDriver}; later each step becomes a {@code vexelray-runtime} daemon.
 */
public interface Driver extends AutoCloseable {

    /** Begins calling {@code steps}. */
    void start(List<Step> steps);

    /** Stops calling them and waits until none is running. */
    @Override
    void close();
}
