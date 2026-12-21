package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.time.SecretEntropy;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/**
 * A server's end of one exchange (M6 plan §6.2, A-8): {@link #SCRAM} for a password, {@link #TOKEN} for a token, the
 * same SCRAM-SHA-256 exchange with the token's secret as the salted password.
 *
 * <p>A name with no login that may succeed, unknown, locked, without a password, a token expired, gets an exchange
 * like any other (A-19): a salt derived from the server's secret, so the same name always gets the same salt, and the
 * engine's iteration count, then a refusal at the proof. The refusal is the same whatever the cause. A proof is good
 * for this exchange only: the server's half of the nonce is new each time, so one recorded and replayed fails.
 */
public final class ScramServer {

    /** SCRAM-SHA-256 with a password (RFC 7677). */
    public static final String SCRAM = "SCRAM-SHA-256";

    /** SCRAM-SHA-256 with a token: the name is its id, the salted password its secret, with no salt or count. */
    public static final String TOKEN = "TOKEN-SHA-256";

    /** A login proved: the role, the token's id or null, and {@code server-final-message} to send. */
    public record Success(String role, String token, String serverFinal) {
    }

    private final String bare;
    private final String serverFirst;
    private final String nonce;
    private final ScramVerifier verifier;
    private final Verifiers.Login login;     // null for a name with no login that may succeed
    private boolean finished;

    private ScramServer(String bare, String serverFirst, String nonce, ScramVerifier verifier,
                        Verifiers.Login login) {
        this.bare = bare;
        this.serverFirst = serverFirst;
        this.nonce = nonce;
        this.verifier = verifier;
        this.login = login;
    }

    /**
     * Starts an exchange from the client's {@code client-first-message}.
     *
     * @param iterations the count a password's unknown name is answered with: the engine's default for new ones
     * @throws IllegalArgumentException if the mechanism or the message is not one this accepts; the text quotes neither
     */
    public static ScramServer start(String mechanism, String clientFirst, Verifiers verifiers, SecretEntropy entropy,
                                    int iterations) {
        return start(mechanism, clientFirst, verifiers, iterations, ScramMessages.newNonce(entropy));
    }

    /** An exchange whose half of the nonce is {@code serverNonce}: for replaying a published exchange. */
    static ScramServer start(String mechanism, String clientFirst, Verifiers verifiers, int iterations,
                             String serverNonce) {
        boolean token = switch (mechanism) {
            case SCRAM -> false;
            case TOKEN -> true;
            default -> throw new IllegalArgumentException("no such mechanism; this server has " + SCRAM + " and "
                    + TOKEN);
        };
        if (!clientFirst.startsWith(ScramMessages.GS2)) {
            throw new IllegalArgumentException("a malformed client-first-message: channel binding and an"
                    + " authorisation identity are not supported");
        }
        String bare = clientFirst.substring(ScramMessages.GS2.length());
        Map<Character, String> a = ScramMessages.attributes(bare, "nr", "client-first-message");
        String name = ScramMessages.name(a.get('n'));
        String clientNonce = a.get('r');
        if (!ScramMessages.nonce(clientNonce)) {
            throw new IllegalArgumentException("a malformed client-first-message: a nonce is at least 16 printable"
                    + " characters, without commas");
        }
        Optional<Verifiers.Login> found = token ? verifiers.token(name) : verifiers.password(name);
        ScramVerifier v = found.map(Verifiers.Login::verifier)
                .orElseGet(() -> fake(name, token, verifiers.serverSecret(), iterations));
        String nonce = clientNonce + serverNonce;
        String serverFirst = "r=" + nonce + ",s=" + Base64.getEncoder().encodeToString(v.salt()) + ",i="
                + v.iterations();
        return new ScramServer(bare, serverFirst, nonce, v, found.orElse(null));
    }

    /** A verifier no proof matches, the same for the same name: what an unknown name is answered by. */
    private static ScramVerifier fake(String name, boolean token, Secret serverSecret, int iterations) {
        byte[] key = serverSecret.bytes();
        byte[] salt = token ? new byte[0] : Arrays.copyOf(Crypto.hmacSha256(key, utf8("salt\0" + name)), 16);
        return new ScramVerifier(salt, token ? 0 : iterations, Crypto.hmacSha256(key, utf8("stored\0" + name)),
                Crypto.hmacSha256(key, utf8("server\0" + name)));
    }

    /** {@code server-first-message}: the nonces, the salt and the count. */
    public String serverFirst() {
        return serverFirst;
    }

    /**
     * Checks the client's {@code client-final-message}. Once only: an exchange is not tried twice.
     *
     * @return the login and the server's signature, or empty if the proof is wrong, the message malformed, or the name
     *         had no login that may succeed: all alike
     */
    public Optional<Success> finish(String clientFinal) {
        if (finished) {
            return Optional.empty();
        }
        finished = true;
        Map<Character, String> a;
        byte[] proof;
        try {
            a = ScramMessages.attributes(clientFinal, "crp", "client-final-message");
            proof = Base64.getDecoder().decode(a.get('p'));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (!a.get('c').equals(ScramMessages.BINDING) || !a.get('r').equals(nonce)) {
            return Optional.empty();
        }
        String withoutProof = clientFinal.substring(0, clientFinal.lastIndexOf(",p="));
        String authMessage = Scram.authMessage(bare, serverFirst, withoutProof);
        boolean ok = Scram.verify(verifier.storedKey(), authMessage, proof);
        if (!ok || login == null) {
            return Optional.empty();
        }
        String serverFinal = "v=" + Base64.getEncoder().encodeToString(
                Scram.serverSignature(verifier.serverKey(), authMessage));
        return Optional.of(new Success(login.role(), login.token(), serverFinal));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
