package dev.vexelray.knowledge.txn;

import java.io.IOException;

/**
 * Work that runs over time, as an object something else calls (slice 1 plan §3): the sequencer, the flusher, the
 * compactor. Libraries own no threads; a driver calls the steps, and later each becomes a {@code vexelray-runtime}
 * daemon.
 *
 * @param name what it is, for diagnostics
 * @param work one bounded unit of work; answers whether there was any, so an idle driver may wait a little
 */
public record Step(String name, Work work) {

    @FunctionalInterface
    public interface Work {
        boolean step() throws IOException;
    }

    public boolean step() throws IOException {
        return work.step();
    }
}
