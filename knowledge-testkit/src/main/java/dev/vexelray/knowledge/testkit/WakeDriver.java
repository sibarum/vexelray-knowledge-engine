package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.shard.Driver;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.knowledge.txn.Wakeup;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Steps a shard only when woken, one plain thread per step, as the {@code vexelray-runtime} step daemons will (slice R
 * plan §6.1, §6.2, R-6): a woken step is called once, and if it reports more work it is woken again, so it goes on
 * batch by batch; a step that reports none parks until the next wake. Nothing polls, so work queued without a wake
 * stays where it is: a test that runs a workload through this driver and sees it finish has shown that every path it
 * took wakes. Wakes before {@link #start} are kept. The first failure stops every step and is kept for the test.
 *
 * <p>No tick: what is due by time alone (the compactor's moving horizon, a vector checkpoint by age) waits for a
 * write. On the runtime a timer wakes those (R-7).
 */
public final class WakeDriver implements Driver, Wakeup {

    /** One step's wake flag, its thread and its counts. */
    private static final class Lane {
        final AtomicBoolean woken = new AtomicBoolean();
        final AtomicLong wakes = new AtomicLong();
        final AtomicLong calls = new AtomicLong();
        volatile Thread thread;
        volatile boolean stepping;
    }

    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private volatile boolean running;

    public WakeDriver() {
        for (String name : Step.NAMES) {
            lanes.put(name, new Lane());
        }
    }

    @Override
    public Wakeup wakeup() {
        return this;
    }

    @Override
    public void wake(String step) {
        Lane lane = lanes.get(step);
        if (lane == null) {
            failure.compareAndSet(null, new IllegalArgumentException("a wake for no step: " + step));
            return;
        }
        lane.wakes.incrementAndGet();
        lane.woken.set(true);
        Thread t = lane.thread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    @Override
    public synchronized void start(List<Step> steps) {
        running = true;
        for (Step s : steps) {
            Lane lane = lanes.get(s.name());
            if (lane == null) {
                throw new IllegalArgumentException("a step with no lane: " + s.name());
            }
            Thread t = Thread.ofPlatform().name("knowledge-wake-" + s.name()).daemon().unstarted(() -> loop(s, lane));
            lane.thread = t;
            threads.add(t);
            t.start();
        }
    }

    private void loop(Step s, Lane lane) {
        while (running) {
            lane.stepping = true;                  // before the flag is taken, so idle never sees neither
            if (!lane.woken.getAndSet(false)) {
                lane.stepping = false;
                LockSupport.park(this);
                continue;
            }
            try {
                lane.calls.incrementAndGet();
                if (s.step()) {
                    lane.woken.set(true);          // more work: its next batch, as the daemon's next frame
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
                running = false;
            } finally {
                lane.stepping = false;
            }
        }
    }

    /**
     * Waits until no step is running or woken, seen twice {@code settleMillis} apart, for at most {@code timeoutMillis}.
     *
     * @return whether it became idle
     */
    public boolean awaitIdle(long settleMillis, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        int quiet = 0;
        while (System.nanoTime() < deadline) {
            quiet = idle() ? quiet + 1 : 0;
            if (quiet == 2) {
                return true;
            }
            Thread.sleep(settleMillis);
        }
        return false;
    }

    private boolean idle() {
        for (Lane lane : lanes.values()) {
            if (lane.stepping || lane.woken.get()) {
                return false;
            }
        }
        return true;
    }

    /** How many times the shard woke the step named {@code name}; its own wakes for its next batch are not counted. */
    public long wakes(String name) {
        return lanes.get(name).wakes.get();
    }

    /** How many times the step named {@code name} was called. */
    public long calls(String name) {
        return lanes.get(name).calls.get();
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
        for (Lane lane : lanes.values()) {
            lane.thread = null;
        }
    }
}
