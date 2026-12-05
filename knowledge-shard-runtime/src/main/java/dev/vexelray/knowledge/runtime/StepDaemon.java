package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Stopping;
import sibarum.atchung.Sender;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A daemon hosting one of the shard's steps (slice R plan §6.2, R-6): on a wake it calls the step once, and if the
 * step reports more work it wakes itself again, which the daemon's frame turns into the next frame's call. No step
 * holds its thread for longer than one call, and an idle step is never called: the daemon is parked on its mailbox.
 *
 * <p>Each step is also called once as the daemon starts. The shard wakes every step as it opens, for what recovery
 * left, but it opens before any daemon's mailbox exists, and a wake nobody hears is dropped.
 *
 * <p>A step that throws throws out of the delivery, and the runtime's fault handling stops the runtime: as
 * {@code LocalDriver}'s first failure stopped every step, now with a supervisor (§6.2).
 */
public abstract class StepDaemon {

    private final Step step;
    private final Sender<Wake> again;
    private final Wake self;
    private final AtomicLong calls = new AtomicLong();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();

    protected StepDaemon(Shard shard, String name, Sender<Wake> again) {
        this.step = shard.steps().stream().filter(s -> s.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("the shard has no step '" + name + "'"));
        this.again = again;
        this.self = new Wake(name);
    }

    /** The step's name, which is the key of the wakes this daemon hears. */
    public final String name() {
        return self.step();
    }

    /** How many times the step has been called: what shows an idle shard calls nothing. */
    public final long calls() {
        return calls.get();
    }

    /**
     * The first failure of the step, or null: it is thrown on to the runtime's fault handling as well, and kept here
     * for whoever reads the daemon, as {@code LocalDriver.failure()} keeps a driver's.
     */
    public final Throwable failure() {
        return failure.get();
    }

    private void failed(Throwable t) {
        failure.compareAndSet(null, t);
    }

    @Started
    public final void started() {
        starting();
        step();
    }

    @Stopping
    public final void stopping() {
        ending();
    }

    /** What a daemon does as it starts, before its first call: a timer's tick, armed. */
    protected void starting() {
    }

    /** What a daemon does as it stops: a timer's tick, cancelled. */
    protected void ending() {
    }

    /** One call of the step, and a wake for the next frame if it has more. */
    protected final void step() {
        boolean more;
        try {
            more = step.step();
        } catch (IOException e) {
            UncheckedIOException x = new UncheckedIOException("the " + name() + " step failed", e);
            failed(x);
            throw x;
        } catch (RuntimeException | Error e) {
            failed(e);
            throw e;
        } finally {
            calls.incrementAndGet();
        }
        if (more) {
            again.send(self);
        }
    }

    /** The wake that sends this daemon round again: a timer's message, for one that ticks. */
    protected final Wake self() {
        return self;
    }
}
