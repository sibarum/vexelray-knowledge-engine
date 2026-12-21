package dev.vexelray.knowledge.api.security;

import java.util.Arrays;
import java.util.Objects;

/**
 * Who a client logs in as (M6 plan §6.6, A-8): a role and its password, or a token. Neither crosses the link: the
 * session proves it holds them (SCRAM-SHA-256). The client derives a password's salted form once it learns the salt,
 * then wipes the password ({@link #wipe}); a reconnect proves the salted form again.
 *
 * <p>{@code toString} shows the role or the token's id, never a secret.
 */
public sealed interface Credentials {

    /** A role's password. The array is the caller's until it is passed here, and wiped once it is used. */
    static Credentials password(String role, char[] password) {
        return new Password(role, password);
    }

    /** A token, as {@link Security#createToken} gave it: {@code kvt_<id>_<secret>}. */
    static Credentials token(String token) {
        return new Token(token);
    }

    /** Overwrites the secret this holds, where it can. */
    void wipe();

    /** A role and its password. */
    final class Password implements Credentials {
        private final String role;
        private final char[] password;

        Password(String role, char[] password) {
            this.role = Objects.requireNonNull(role, "role");
            this.password = Objects.requireNonNull(password, "password");
        }

        public String role() {
            return role;
        }

        /** The password itself, not a copy: the mechanism reads it once and wipes it. */
        public char[] password() {
            return password;
        }

        @Override
        public void wipe() {
            Arrays.fill(password, '\0');
        }

        @Override
        public String toString() {
            return "password of " + role;
        }
    }

    /** A token's text. A {@code String} cannot be wiped: hold a token in a file or a vault, not in a heap dump. */
    final class Token implements Credentials {
        private final String token;

        Token(String token) {
            this.token = Objects.requireNonNull(token, "token");
        }

        public String token() {
            return token;
        }

        @Override
        public void wipe() {
        }

        @Override
        public String toString() {
            int end = token.indexOf('_', 4);
            return "token " + (token.startsWith("kvt_") && end > 4 ? token.substring(4, end) : "(malformed)");
        }
    }
}
