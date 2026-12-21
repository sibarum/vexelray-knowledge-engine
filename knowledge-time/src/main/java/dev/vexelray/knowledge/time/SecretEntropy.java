package dev.vexelray.knowledge.time;

/**
 * Randomness for secrets (M6 plan §3): nonces, salts, token secrets and the server's secret. In production it is the
 * operating system's, through {@code knowledge-auth}'s {@code Crypto.secretEntropy()}, the one module that names
 * {@code java.security}; tests seed it, so an exchange can be replayed. Unlike {@link Entropy}, it is for secrets, and
 * it is thread-safe.
 */
public interface SecretEntropy {

    /** Fills {@code out} with random bytes. */
    void nextBytes(byte[] out);

    /** {@code n} random bytes. */
    default byte[] bytes(int n) {
        byte[] out = new byte[n];
        nextBytes(out);
        return out;
    }

    /**
     * A sequence fixed by {@code seed}, for tests only: anyone who knows the seed knows every secret drawn from it.
     */
    static SecretEntropy seeded(long seed) {
        Entropy e = Entropy.seeded(seed);
        return out -> {
            synchronized (e) {
                for (int i = 0; i < out.length; i += 8) {
                    long v = e.nextLong();
                    for (int j = 0; j < 8 && i + j < out.length; j++) {
                        out[i + j] = (byte) (v >>> (8 * j));
                    }
                }
            }
        };
    }
}
