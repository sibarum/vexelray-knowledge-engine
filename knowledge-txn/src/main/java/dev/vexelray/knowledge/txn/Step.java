package dev.vexelray.knowledge.txn;

import java.io.IOException;
import java.util.List;

/**
 * Work that runs over time, as an object something else calls (slice 1 plan §3): the sequencer, the flusher, the
 * compactor, the index builder, the vector step and the coverage step. Libraries own no threads; a driver calls the
 * steps, and on {@code vexelray-runtime} each is a daemon, called when a {@link Wakeup} names it.
 *
 * @param name what it is: one of {@link #NAMES}
 * @param work one bounded unit of work; answers whether there was any, so an idle driver may wait a little, and a
 *             driver that steps on wakes calls it again for its next batch
 */
public record Step(String name, Work work) {

    public static final String SEQUENCER = "sequencer";
    public static final String FLUSHER = "flusher";
    public static final String COMPACTOR = "compactor";
    public static final String BUILDER = "builder";
    public static final String VECTORS = "vectors";
    public static final String COVERAGE = "coverage";

    /** Every step's name, in the order {@link Shard#steps()} lists them. */
    public static final List<String> NAMES = List.of(SEQUENCER, FLUSHER, COMPACTOR, BUILDER, VECTORS, COVERAGE);

    @FunctionalInterface
    public interface Work {
        boolean step() throws IOException;
    }

    public boolean step() throws IOException {
        return work.step();
    }
}
