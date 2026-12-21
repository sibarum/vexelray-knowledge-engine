package dev.vexelray.knowledge.api.security;

import java.util.Objects;

/**
 * A token's public facts (M6 plan A-9): its id, the role it logs in as, when it was made and when it expires. Its
 * secret is shown once, when it is made ({@link Security#createToken}), and never stored: the engine keeps only its
 * {@link ScramVerifier}.
 *
 * @param id            its id: 16 lowercase hex digits
 * @param role          the role it logs in as
 * @param createdMicros when it was made, in microseconds since the epoch by the engine's clock
 * @param expiresMicros when it stops logging in, the same way; 0 for never
 */
public record TokenInfo(String id, String role, long createdMicros, long expiresMicros) {

    public TokenInfo {
        Objects.requireNonNull(role, "role");
        if (!isId(id)) {
            throw new IllegalArgumentException("a token's id is 16 lowercase hex digits");
        }
        if (expiresMicros < 0) {
            throw new IllegalArgumentException("a token expires at a time, or at 0 for never");
        }
    }

    /** Whether it has expired at {@code nowMicros}. */
    public boolean expired(long nowMicros) {
        return expiresMicros != 0 && nowMicros >= expiresMicros;
    }

    /** Whether {@code id} is a token's id: 16 lowercase hex digits. */
    public static boolean isId(String id) {
        if (id == null || id.length() != 16) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) {
                return false;
            }
        }
        return true;
    }
}
