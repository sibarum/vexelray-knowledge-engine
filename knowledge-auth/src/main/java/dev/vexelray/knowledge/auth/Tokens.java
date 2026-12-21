package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.time.SecretEntropy;

import java.util.Base64;
import java.util.HexFormat;

/**
 * Tokens (M6 plan A-8, A-9): an id and a 256-bit secret, written {@code kvt_<id>_<secret>}, the secret in unpadded
 * base64url. A token logs in by {@link ScramServer#TOKEN}, SCRAM-SHA-256 with the secret as the salted password: its
 * 256 bits need no stretching, so the verifier has no salt and no iterations. As with a password, the secret never
 * crosses the link, and the stored verifier proves nothing.
 */
public final class Tokens {

    /** The bytes of a token's secret. */
    public static final int SECRET = 32;

    private static final String PREFIX = "kvt_";

    /** A token made: its text, shown once, and what is stored. */
    public record Made(String text, TokenInfo info, ScramVerifier verifier) {
        @Override
        public String toString() {
            return "Made[" + info + "]";
        }
    }

    /** A token's text read: its id and its secret. */
    public record Parsed(String id, Secret secret) {
    }

    private Tokens() {
    }

    /** A new token for {@code role}, made at {@code createdMicros}, expiring at {@code expiresMicros} (0 for never). */
    public static Made create(String role, long createdMicros, long expiresMicros, SecretEntropy entropy) {
        String id = HexFormat.of().formatHex(entropy.bytes(8));
        byte[] secret = entropy.bytes(SECRET);
        try {
            String text = PREFIX + id + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
            return new Made(text, new TokenInfo(id, role, createdMicros, expiresMicros), verifier(secret));
        } finally {
            java.util.Arrays.fill(secret, (byte) 0);
        }
    }

    /** The verifier of a token's secret. */
    static ScramVerifier verifier(byte[] secret) {
        return Passwords.of(new byte[0], 0, secret);
    }

    /**
     * The id and secret of a token's text.
     *
     * @throws IllegalArgumentException if it is not a token's text; the message does not quote it
     */
    public static Parsed parse(String text) {
        if (text.length() < PREFIX.length() + 17 || !text.startsWith(PREFIX) || text.charAt(PREFIX.length() + 16) != '_') {
            throw new IllegalArgumentException("not a token: a token is kvt_<id>_<secret>");
        }
        String id = text.substring(PREFIX.length(), PREFIX.length() + 16);
        if (!TokenInfo.isId(id)) {
            throw new IllegalArgumentException("not a token: its id is 16 lowercase hex digits");
        }
        byte[] secret;
        try {
            secret = Base64.getUrlDecoder().decode(text.substring(PREFIX.length() + 17));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("not a token: its secret is not base64url");
        }
        if (secret.length != SECRET) {
            throw new IllegalArgumentException("not a token: its secret is " + SECRET + " bytes");
        }
        return new Parsed(id, new Secret(secret));
    }
}
