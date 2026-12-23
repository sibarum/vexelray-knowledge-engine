package dev.vexelray.knowledge.runtime;

import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Holds the shard's directory while its runtime runs, so that neither a second server nor the tool that forms replicas
 * changes it meanwhile. Made before the shard and closed after it.
 */
public final class StoreLock implements AutoCloseable {

    private final Closeable held;

    StoreLock(Closeable held) {
        this.held = held;
    }

    @Override
    public void close() {
        try {
            held.close();
        } catch (IOException e) {
            throw new UncheckedIOException("could not let go of the shard's directory", e);
        }
    }
}
