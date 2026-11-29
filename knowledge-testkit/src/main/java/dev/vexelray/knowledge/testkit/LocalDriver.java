package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.shard.Driver;
import dev.vexelray.knowledge.txn.Step;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Steps a shard on plain threads, one per step, for tests (slice 1 plan §5): the stand-in for the
 * {@code vexelray-runtime} daemons that will host the steps later. A step with no work parks briefly. The first
 * failure stops every step and is kept for the test to see.
 */
public final class LocalDriver implements Driver {

    private final long idleNanos;
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private volatile boolean running;

    public LocalDriver() {
        this(100_000);
    }

    /** @param idleNanos how long a step with no work waits before trying again */
    public LocalDriver(long idleNanos) {
        this.idleNanos = idleNanos;
    }

    @Override
    public synchronized void start(List<Step> steps) {
        running = true;
        for (Step s : steps) {
            threads.add(Thread.ofPlatform().name("knowledge-" + s.name()).daemon().start(() -> loop(s)));
        }
    }

    private void loop(Step s) {
        while (running) {
            try {
                if (!s.step()) {
                    LockSupport.parkNanos(idleNanos);
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                running = false;
            }
        }
    }

    /** The first step failure, or null. */
    public Throwable failure() {
        return failure.get();
    }

    @Override
    public synchronized void close() {
        running = false;
        for (Thread t : threads) {
            LockSupport.unpark(t);
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        threads.clear();
    }
}
