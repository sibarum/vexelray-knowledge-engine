package dev.vexelray.knowledge.api.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * What the engine stores to check a proof (M6 plan A-9): SCRAM-SHA-256's salt, iteration count, {@code StoredKey} and
 * {@code ServerKey} (RFC 5802 §3). No proof can be made from it, and it never leaves the shard once stored. A password's
 * verifier is made where the password is typed, by the client, so the password never crosses a link. A token's is made
 * the same way from its 256-bit secret, with no salt and no iterations: the secret needs no stretching.
 *
 * @param salt       the salt; empty for a token
 * @param iterations PBKDF2's count; 0 for a token
 * @param storedKey  {@code H(HMAC(SaltedPassword, "Client Key"))}, 32 bytes
 * @param serverKey  {@code HMAC(SaltedPassword, "Server Key")}, 32 bytes
 */
public record ScramVerifier(byte[] salt, int iterations, byte[] storedKey, byte[] serverKey) {

    public ScramVerifier {
        salt = salt.clone();
        storedKey = storedKey.clone();
        serverKey = serverKey.clone();
        if (iterations < 0 || storedKey.length != 32 || serverKey.length != 32 || salt.length > 64) {
            throw new IllegalArgumentException("a SCRAM-SHA-256 verifier has keys of 32 bytes, a salt of at most 64 and"
                    + " a count of 0 or more");
        }
        if ((iterations == 0) != (salt.length == 0)) {
            throw new IllegalArgumentException("a verifier has a salt and a count, as a password's, or neither, as a"
                    + " token's");
        }
    }

    @Override
    public byte[] salt() {
        return salt.clone();
    }

    @Override
    public byte[] storedKey() {
        return storedKey.clone();
    }

    @Override
    public byte[] serverKey() {
        return serverKey.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ScramVerifier v && iterations == v.iterations && Arrays.equals(salt, v.salt)
                && Arrays.equals(storedKey, v.storedKey) && Arrays.equals(serverKey, v.serverKey);
    }

    @Override
    public int hashCode() {
        return Objects.hash(iterations, Arrays.hashCode(salt), Arrays.hashCode(storedKey));
    }

    /** Hides the keys: a verifier is no secret to log in with, but it is kept out of logs all the same (§1 item 6). */
    @Override
    public String toString() {
        return "ScramVerifier[iterations=" + iterations + ", keys hidden]";
    }
}
