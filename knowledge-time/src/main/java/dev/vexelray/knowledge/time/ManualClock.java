package dev.vexelray.knowledge.time;

/**
 * A physical clock that moves only when told to, forwards or backwards. For deterministic tests; it lives here
 * rather than in {@code knowledge-testkit} because the time module's own tests need it and the testkit sits above
 * the time module. Thread-safe.
 */
public final class ManualClock implements PhysicalClock {

    private volatile long micros;

    public ManualClock(long micros) {
        this.micros = micros;
    }

    @Override
    public long nowMicros() {
        return micros;
    }

    /** Sets the time, earlier or later. */
    public void set(long micros) {
        this.micros = micros;
    }

    /** Moves the time forward to {@code micros} rather than waiting for it. */
    @Override
    public synchronized void waitUntil(long micros) {
        this.micros = Math.max(this.micros, micros);
    }

    /** Moves the time by {@code delta}, which may be negative. */
    public synchronized void advance(long delta) {
        micros = Math.addExact(micros, delta);
    }
}
