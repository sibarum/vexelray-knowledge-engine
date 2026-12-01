package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.txn.Step;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * A driver that steps only when told to, on the caller's thread: for deterministic tests. A blocking
 * {@code commit} on the same thread would wait for a step that never comes; use {@code commitAsync} and then
 * {@link #runUntilIdle()}.
 */
public final class ManualDriver implements Driver {

    private volatile List<Step> steps = List.of();

    @Override
    public void start(List<Step> steps) {
        this.steps = List.copyOf(steps);
    }

    /** Calls every step once; answers whether any had work. */
    public boolean stepAll() {
        boolean any = false;
        for (Step s : steps) {
            try {
                any |= s.step();
            } catch (IOException e) {
                throw new UncheckedIOException(s.name() + " failed", e);
            }
        }
        return any;
    }

    /** Calls each step {@code which} takes, by name, once; answers whether any had work. */
    public boolean stepAll(java.util.function.Predicate<String> which) {
        boolean any = false;
        for (Step s : steps) {
            if (which.test(s.name())) {
                try {
                    any |= s.step();
                } catch (IOException e) {
                    throw new UncheckedIOException(s.name() + " failed", e);
                }
            }
        }
        return any;
    }

    /** Steps until no step has work. */
    public void runUntilIdle() {
        while (stepAll()) {
            // keep going
        }
    }

    @Override
    public void close() {
        steps = List.of();
    }
}
