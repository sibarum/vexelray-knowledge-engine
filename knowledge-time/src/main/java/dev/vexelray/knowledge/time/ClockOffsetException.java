package dev.vexelray.knowledge.time;

import dev.vexelray.knowledge.api.Timestamp;

/**
 * An observed timestamp more than {@code max_offset} ahead of the physical clock. The {@link Hlc} refuses it and
 * stays as it was: taking it would put the HLC further ahead of physical time than the configured bound allows.
 */
public final class ClockOffsetException extends RuntimeException {

    private final Timestamp observed;
    private final long physicalMicros;

    public ClockOffsetException(Timestamp observed, long physicalMicros, long maxOffsetMicros) {
        super("observed " + observed + " is more than " + maxOffsetMicros + " µs ahead of the physical clock at "
                + physicalMicros);
        this.observed = observed;
        this.physicalMicros = physicalMicros;
    }

    /** The timestamp refused. */
    public Timestamp observed() {
        return observed;
    }

    /** The physical clock when it was refused. */
    public long physicalMicros() {
        return physicalMicros;
    }
}
