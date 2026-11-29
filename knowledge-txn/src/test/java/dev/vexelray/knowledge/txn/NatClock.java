package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Timestamp;

/**
 * The Lean model's clock: a natural number {@code n}, as the timestamp {@code (n µs, 0)}. {@link #tick()} is
 * {@code clock + 1}, {@link #above} is {@code t + 1}, {@link #advance} is the model's {@code tick d}.
 */
final class NatClock implements SequencerClock {

    private long n;

    NatClock(long n) {
        this.n = n;
    }

    static Timestamp ts(long n) {
        return Timestamp.ofMicros(n);
    }

    long value() {
        return n;
    }

    void advance(long d) {
        n += d;
    }

    @Override
    public synchronized Timestamp now() {
        return ts(n);
    }

    @Override
    public synchronized Timestamp current() {
        return ts(n);
    }

    @Override
    public synchronized Timestamp tick() {
        return ts(++n);
    }

    @Override
    public Timestamp above(Timestamp t) {
        return ts(t.wallMicros() + 1);
    }

    @Override
    public synchronized void raise(Timestamp t) {
        n = Math.max(n, t.wallMicros());
    }
}
