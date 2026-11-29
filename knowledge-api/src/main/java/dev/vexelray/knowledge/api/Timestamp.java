package dev.vexelray.knowledge.api;

/**
 * A hybrid-logical-clock timestamp: wall time in microseconds since the Unix epoch, and a logical counter that orders
 * events within one microsecond. Totally ordered by wall time, then counter. Commit timestamps, snapshots and the
 * timestamp cache all use it.
 *
 * <p>Encoded as {@value #BYTES} bytes, big-endian: the wall time then the counter. Both are non-negative, so the
 * bytes order as the timestamps do.
 *
 * @param wallMicros microseconds since the Unix epoch, at least 0
 * @param logical    the counter, at least 0
 */
public record Timestamp(long wallMicros, int logical) implements Comparable<Timestamp> {

    /** Bytes per encoded timestamp. */
    public static final int BYTES = 12;

    /** The lowest timestamp: below every timestamp a clock issues. */
    public static final Timestamp ZERO = new Timestamp(0, 0);

    /** The highest timestamp: above every timestamp a clock issues. For seeking to a key's newest version. */
    public static final Timestamp MAX = new Timestamp(Long.MAX_VALUE, Integer.MAX_VALUE);

    public Timestamp {
        if (wallMicros < 0 || logical < 0) {
            throw new IllegalArgumentException("negative timestamp: " + wallMicros + "." + logical);
        }
    }

    /** The timestamp at the start of microsecond {@code wallMicros}. */
    public static Timestamp ofMicros(long wallMicros) {
        return new Timestamp(wallMicros, 0);
    }

    /** The least timestamp above this one. A full counter moves to the next microsecond. */
    public Timestamp next() {
        return logical == Integer.MAX_VALUE ? new Timestamp(Math.addExact(wallMicros, 1), 0)
                : new Timestamp(wallMicros, logical + 1);
    }

    /**
     * The greatest timestamp below this one: the inverse of {@link #next()}.
     *
     * @throws IllegalStateException for {@link #ZERO}
     */
    public Timestamp previous() {
        if (logical > 0) {
            return new Timestamp(wallMicros, logical - 1);
        }
        if (wallMicros == 0) {
            throw new IllegalStateException("nothing is below " + this);
        }
        return new Timestamp(wallMicros - 1, Integer.MAX_VALUE);
    }

    /**
     * This timestamp moved by {@code micros} of wall time, counter kept, for windows such as
     * {@code [now − X, now + max_offset]}. Below zero it stops at {@link #ZERO}.
     */
    public Timestamp plusMicros(long micros) {
        long wall = Math.addExact(wallMicros, micros);
        return wall < 0 ? ZERO : new Timestamp(wall, logical);
    }

    /** The earlier of the two. */
    public static Timestamp min(Timestamp a, Timestamp b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /** The later of the two. */
    public static Timestamp max(Timestamp a, Timestamp b) {
        return a.compareTo(b) >= 0 ? a : b;
    }

    public boolean isAfter(Timestamp other) {
        return compareTo(other) > 0;
    }

    public boolean isBefore(Timestamp other) {
        return compareTo(other) < 0;
    }

    @Override
    public int compareTo(Timestamp other) {
        int c = Long.compare(wallMicros, other.wallMicros);
        return c != 0 ? c : Integer.compare(logical, other.logical);
    }

    /** Writes the {@value #BYTES} bytes at {@code offset}. */
    public void writeTo(byte[] out, int offset) {
        for (int i = 0; i < 8; i++) {
            out[offset + i] = (byte) (wallMicros >>> (56 - 8 * i));
        }
        for (int i = 0; i < 4; i++) {
            out[offset + 8 + i] = (byte) (logical >>> (24 - 8 * i));
        }
    }

    /** The {@value #BYTES} bytes. */
    public byte[] toBytes() {
        byte[] b = new byte[BYTES];
        writeTo(b, 0);
        return b;
    }

    /**
     * Reads {@value #BYTES} bytes at {@code offset}.
     *
     * @throws IllegalArgumentException if they are not a timestamp (a negative part)
     */
    public static Timestamp readFrom(byte[] in, int offset) {
        long wall = 0;
        for (int i = 0; i < 8; i++) {
            wall = wall << 8 | (in[offset + i] & 0xFF);
        }
        int logical = 0;
        for (int i = 0; i < 4; i++) {
            logical = logical << 8 | (in[offset + 8 + i] & 0xFF);
        }
        return new Timestamp(wall, logical);
    }

    /** {@code wall.logical}, the wall time in microseconds. */
    @Override
    public String toString() {
        return wallMicros + "." + logical;
    }
}
