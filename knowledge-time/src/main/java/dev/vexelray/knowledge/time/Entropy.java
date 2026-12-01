package dev.vexelray.knowledge.time;

/**
 * Randomness: the one place the engine draws it (slice 1 plan §3), so what depends on it can be replayed from a seed.
 * Not for secrets. Not thread-safe; each user holds its own.
 */
public interface Entropy {

    /** The next 64 random bits. */
    long nextLong();

    /** A double uniform in [0, 1), from the top 53 bits of {@link #nextLong}. */
    default double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53;
    }

    /**
     * A sequence fixed by {@code seed}: SplitMix64 (Steele, Lea and Flood), the same on every JVM and in a native
     * image, so a structure built from it is the same wherever it is built.
     */
    static Entropy seeded(long seed) {
        return new Entropy() {
            private long state = seed;

            @Override
            public long nextLong() {
                long z = state += 0x9E3779B97F4A7C15L;
                z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
                z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
                return z ^ (z >>> 31);
            }
        };
    }
}
