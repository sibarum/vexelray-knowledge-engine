package dev.vexelray.knowledge.time;

import java.time.Instant;

/**
 * Physical time: the one place the engine reads the wall clock, so crash and concurrency tests can run on a
 * {@link ManualClock}. A physical clock may jump backwards (an NTP step); the {@link Hlc} above it never does.
 */
public interface PhysicalClock {

    /** Microseconds since the Unix epoch, now. */
    long nowMicros();

    /** The system's UTC clock. */
    static PhysicalClock system() {
        return SystemClock.INSTANCE;
    }

    /** The system clock. */
    enum SystemClock implements PhysicalClock {
        INSTANCE;

        @Override
        public long nowMicros() {
            Instant now = Instant.now();
            return Math.addExact(Math.multiplyExact(now.getEpochSecond(), 1_000_000L), now.getNano() / 1000);
        }
    }
}
