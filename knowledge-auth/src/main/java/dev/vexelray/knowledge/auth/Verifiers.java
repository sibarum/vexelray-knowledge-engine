package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.security.ScramVerifier;

import java.util.Optional;

/**
 * Where a server's end of an exchange reads what it checks a proof against (M6 plan §6.2): the stored verifiers, which
 * {@code knowledge-shard} reads from {@code $credential}. So this module needs no server code.
 *
 * <p>Each lookup answers only a login that may succeed: a role that may log in, is not locked, and has a password; a
 * token that has not expired, of such a role. Anything else is absent, and gets the same exchange as an unknown name,
 * with a verifier no proof matches, so the reply tells nothing of why (A-19).
 */
public interface Verifiers {

    /**
     * A login that may succeed: the role it is, the verifier to check its proof against, and for a token its id.
     *
     * @param token the token's id, or null for a password
     */
    record Login(String role, ScramVerifier verifier, String token) {
    }

    /** {@code role}'s password, if it may log in by one now. */
    Optional<Login> password(String role);

    /** The token {@code id}, if it may log in now. */
    Optional<Login> token(String id);

    /**
     * The server's secret, made once per store and kept: what an unknown name's salt is derived from, so the same name
     * always gets the same salt, as a real one would (A-19).
     */
    Secret serverSecret();
}
