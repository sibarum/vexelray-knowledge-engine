package dev.vexelray.knowledge.time;

import dev.vexelray.knowledge.api.Timestamp;

/**
 * A hybrid logical clock (Kulkarni et al., 2014) over a {@link PhysicalClock}: every timestamp it issues is above
 * every timestamp it issued or observed before, and its wall part tracks physical time.
 *
 * <ul>
 *   <li>{@link #now()} is a local event: the physical time if that is ahead, else the last timestamp's
 *       {@link Timestamp#next() next}.</li>
 *   <li>{@link #observe(Timestamp)} takes in a timestamp from elsewhere (a message, a trusted client's stamp, a
 *       timestamp-cache entry) and answers a timestamp above it and above the clock.</li>
 *   <li>An observed timestamp more than {@code max_offset} ahead of the physical clock is <b>refused</b> with
 *       {@link ClockOffsetException}, and the clock is unchanged. So the HLC never leads its physical clock by more
 *       than {@code max_offset} plus the counter's spill: proved as {@code hlc_lead} in
 *       {@code proofs/KnowledgeProofs/ClockSync.lean}, whose {@code hlcStep} this follows.</li>
 * </ul>
 *
 * Leading commit stamps (architecture.md §11.1.1) are deliberately ahead and are not HLC observations; they never come
 * here. Thread-safe: any thread may take a timestamp.
 */
public final class Hlc {

    private final PhysicalClock clock;
    private final long maxOffsetMicros;
    private Timestamp last;

    /**
     * An HLC starting at the physical time, or above {@code floor} if that is later: after a restart, the highest
     * timestamp the node may have issued before it, so nothing issued now repeats or precedes it.
     *
     * @param maxOffsetMicros the bound on clock offset, {@code max_offset}; at least 0
     */
    public Hlc(PhysicalClock clock, long maxOffsetMicros, Timestamp floor) {
        if (maxOffsetMicros < 0) {
            throw new IllegalArgumentException("max_offset " + maxOffsetMicros);
        }
        this.clock = clock;
        this.maxOffsetMicros = maxOffsetMicros;
        this.last = floor;
    }

    /** An HLC with no history. */
    public Hlc(PhysicalClock clock, long maxOffsetMicros) {
        this(clock, maxOffsetMicros, Timestamp.ZERO);
    }

    /** {@code max_offset}, in microseconds. */
    public long maxOffsetMicros() {
        return maxOffsetMicros;
    }

    /** The physical clock beneath. */
    public PhysicalClock physical() {
        return clock;
    }

    /** A new timestamp, above every one issued or observed before. */
    public synchronized Timestamp now() {
        long pt = physical(clock);
        last = pt > last.wallMicros() ? Timestamp.ofMicros(pt) : last.next();
        return last;
    }

    /**
     * Takes in {@code observed} and answers a new timestamp above it and above every one issued or observed before.
     *
     * @throws ClockOffsetException if {@code observed} is more than {@code max_offset} ahead of the physical clock;
     *                              the clock is then unchanged
     */
    public synchronized Timestamp observe(Timestamp observed) {
        long pt = physical(clock);
        if (observed.wallMicros() > pt + maxOffsetMicros) {
            throw new ClockOffsetException(observed, pt, maxOffsetMicros);
        }
        Timestamp high = Timestamp.max(last, observed);
        last = pt > high.wallMicros() ? Timestamp.ofMicros(pt) : high.next();
        return last;
    }

    /** The last timestamp issued or observed, without issuing one. */
    public synchronized Timestamp current() {
        return last;
    }

    /** Whether {@code t} is within {@code max_offset} of the physical clock's future: what {@link #observe} takes. */
    public boolean withinOffset(Timestamp t) {
        return t.wallMicros() <= physical(clock) + maxOffsetMicros;
    }

    private static long physical(PhysicalClock clock) {
        long pt = clock.nowMicros();
        if (pt < 0) {
            throw new IllegalStateException("physical clock before the epoch: " + pt);
        }
        return pt;
    }
}
