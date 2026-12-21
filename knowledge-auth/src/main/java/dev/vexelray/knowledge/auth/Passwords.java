package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.time.SecretEntropy;

import java.util.Arrays;

/** A password's verifier (M6 plan A-9), made where the password is typed. */
public final class Passwords {

    /** The iteration count a verifier is made with by default (A-9): PBKDF2's cost, paid by the client once a connect. */
    public static final int ITERATIONS = 600_000;

    /**
     * The least a client accepts from a server (RFC 7677 §4): a server that asks for fewer would get a proof cheap to
     * guess the password from.
     */
    public static final int MIN_ITERATIONS = 4096;

    private Passwords() {
    }

    /** The verifier of {@code password}, with a new 16-byte salt and {@code iterations}. Wipes the password. */
    public static ScramVerifier verifier(char[] password, SecretEntropy entropy, int iterations) {
        if (iterations < MIN_ITERATIONS) {
            Arrays.fill(password, '\0');
            throw new IllegalArgumentException("a password's verifier takes at least " + MIN_ITERATIONS
                    + " iterations, not " + iterations);
        }
        byte[] salt = entropy.bytes(16);
        byte[] salted = Scram.saltedPassword(password, salt, iterations);
        Arrays.fill(password, '\0');
        try {
            return of(salt, iterations, salted);
        } finally {
            Arrays.fill(salted, (byte) 0);
        }
    }

    /** The verifier of a salted password. */
    static ScramVerifier of(byte[] salt, int iterations, byte[] salted) {
        byte[] clientKey = Scram.clientKey(salted);
        try {
            return new ScramVerifier(salt, iterations, Scram.storedKey(clientKey), Scram.serverKey(salted));
        } finally {
            Arrays.fill(clientKey, (byte) 0);
        }
    }
}
