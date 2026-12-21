package dev.vexelray.knowledge.auth;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import dev.vexelray.knowledge.time.SecretEntropy;

import java.util.Arrays;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The JDK's primitives that authentication is built on (M6, A-10): SHA-256, HMAC-SHA-256, PBKDF2-HMAC-SHA-256 and a
 * {@link SecureRandom}. Each is asked for by a constant algorithm name, so native-image finds the security services it
 * needs with no reachability config. {@link KnownAnswers} checks them against published vectors.
 *
 * <p>This is the one class of the engine that names {@code java.security} and {@code javax.crypto} for hashing and
 * MACs. Nothing here is hand-written crypto.
 */
public final class Crypto {

    /** The length of a SHA-256 digest, an HMAC-SHA-256 and a SCRAM-SHA-256 key, in bytes. */
    public static final int LENGTH = 32;

    private Crypto() {
    }

    /** SHA-256 of {@code data}. */
    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /** HMAC-SHA-256 of {@code data} under {@code key}. */
    public static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    /**
     * PBKDF2 with HMAC-SHA-256: {@code length} bytes derived from {@code password}, which the JDK encodes as UTF-8,
     * {@code salt} and {@code iterations}. SCRAM's {@code Hi} is this with a length of {@link #LENGTH}.
     */
    public static byte[] pbkdf2Sha256(char[] password, byte[] salt, int iterations, int length) {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, length * 8);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2WithHmacSHA256 is not available", e);
        } finally {
            spec.clearPassword();
        }
    }

    /** Whether {@code a} and {@code b} are equal, in time that does not depend on where they differ. */
    public static boolean same(byte[] a, byte[] b) {
        return MessageDigest.isEqual(a, b);
    }

    /** {@code a} XOR {@code b}, which must be the same length. */
    public static byte[] xor(byte[] a, byte[] b) {
        if (a.length != b.length) {
            throw new IllegalArgumentException("xor of " + a.length + " and " + b.length + " bytes");
        }
        byte[] out = Arrays.copyOf(a, a.length);
        for (int i = 0; i < out.length; i++) {
            out[i] ^= b[i];
        }
        return out;
    }

    /**
     * A new {@link SecureRandom}, the operating system's, for secrets: nonces, salts and tokens. Production code reaches
     * it through the engine's secret entropy interface, so tests can seed it (M6 plan §3).
     */
    public static SecureRandom secureRandom() {
        return new SecureRandom();
    }

    /** Secret entropy from the operating system's {@link SecureRandom}: what production draws nonces, salts and tokens
     * from. */
    public static SecretEntropy secretEntropy() {
        SecureRandom random = new SecureRandom();
        return random::nextBytes;
    }
}
