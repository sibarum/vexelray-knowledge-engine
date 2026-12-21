package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.time.SecretEntropy;

import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * A client's end of SCRAM-SHA-256 (RFC 5802, RFC 7677), for a password or a token (M6 plan A-8). One per set of
 * credentials, and one {@link Exchange} per connect, since a reconnect authenticates again.
 *
 * <p>A password is read once: the first exchange salts it, as the server's salt and count say, and wipes it. Later
 * exchanges prove the salted password, which is all a reconnect needs (A-8: the client keeps SCRAM's salted password,
 * not the password). A server that asks with another salt, the password having changed, is refused here: connecting
 * again needs the password. A server that asks for fewer than {@link Passwords#MIN_ITERATIONS} is refused, since its
 * proof would be cheap to guess the password from.
 */
public final class ScramClient {

    private final String mechanism;
    private final String user;
    private char[] password;                 // until the first exchange salts it
    private Secret salted;                   // a token's secret, or the salted password once made
    private byte[] salt;
    private int iterations;

    private ScramClient(String mechanism, String user, char[] password, Secret salted) {
        this.mechanism = mechanism;
        this.user = user;
        this.password = password;
        this.salted = salted;
    }

    /** The client end for {@code credentials}. A token that is not one is refused here. */
    public static ScramClient of(Credentials credentials) {
        return switch (credentials) {
            case Credentials.Password p -> new ScramClient(ScramServer.SCRAM, p.role(), p.password(), null);
            case Credentials.Token t -> {
                Tokens.Parsed parsed;
                try {
                    parsed = Tokens.parse(t.token());
                } catch (IllegalArgumentException e) {
                    throw new EngineException(e.getMessage());
                }
                yield new ScramClient(ScramServer.TOKEN, parsed.id(), null, parsed.secret());
            }
        };
    }

    /** The mechanism: {@link ScramServer#SCRAM} or {@link ScramServer#TOKEN}. */
    public String mechanism() {
        return mechanism;
    }

    /** The name it logs in by: a role's, or a token's id. */
    public String user() {
        return user;
    }

    /** A new exchange, with a new nonce. */
    public synchronized Exchange start(SecretEntropy entropy) {
        return start(ScramMessages.newNonce(entropy));
    }

    /** An exchange with {@code nonce}: for replaying a published exchange. */
    Exchange start(String nonce) {
        return new Exchange(nonce);
    }

    /** Wipes what this holds. */
    public synchronized void wipe() {
        if (password != null) {
            Arrays.fill(password, '\0');
        }
        if (salted != null) {
            salted.wipe();
        }
    }

    /** The salted password for {@code salt} and {@code count}: made once, from the password. */
    private synchronized byte[] salted(byte[] salt, int count) {
        if (mechanism.equals(ScramServer.TOKEN)) {
            if (salt.length != 0 || count != 0) {
                throw new EngineException("authentication failed: the server asked a token for a salt");
            }
            return salted.bytes();
        }
        if (count < Passwords.MIN_ITERATIONS) {
            throw new EngineException("authentication failed: the server asked for " + count
                    + " iterations, fewer than " + Passwords.MIN_ITERATIONS);
        }
        if (salted == null) {
            if (password == null) {
                throw new EngineException("authentication failed: the password was wiped");
            }
            salted = new Secret(Scram.saltedPassword(password, salt, count));
            Arrays.fill(password, '\0');
            password = null;
            this.salt = salt.clone();
            this.iterations = count;
        } else if (!Arrays.equals(this.salt, salt) || this.iterations != count) {
            throw new EngineException("authentication failed: the server asks for the password with a new salt, so"
                    + " it has changed; connect again with the password");
        }
        return salted.bytes();
    }

    /** One exchange: the first message, the proof for the server's answer, and the check of its signature. */
    public final class Exchange {

        private final String nonce;
        private String authMessage;
        private byte[] serverKey;

        Exchange(String nonce) {
            this.nonce = nonce;
        }

        /** {@code client-first-message}: the GS2 header, the name and the nonce. */
        public String first() {
            return ScramMessages.GS2 + bare();
        }

        private String bare() {
            return "n=" + ScramMessages.saslName(user) + ",r=" + nonce;
        }

        /**
         * {@code client-final-message}, with its proof, for the server's {@code server-first-message}.
         *
         * @throws EngineException if it is malformed or asks for what this refuses
         */
        public String respond(String serverFirst) {
            Map<Character, String> a;
            byte[] salt;
            int count;
            try {
                a = ScramMessages.attributes(serverFirst, "rsi", "server-first-message");
                salt = Base64.getDecoder().decode(a.get('s'));
                count = Integer.parseInt(a.get('i'));
            } catch (IllegalArgumentException e) {
                throw new EngineException("authentication failed: the server's challenge is malformed");
            }
            String combined = a.get('r');
            if (!combined.startsWith(nonce) || combined.length() == nonce.length()
                    || !ScramMessages.nonce(combined)) {
                throw new EngineException("authentication failed: the server's nonce does not extend this one");
            }
            byte[] saltedPassword = salted(salt, count);
            String withoutProof = "c=" + ScramMessages.BINDING + ",r=" + combined;
            authMessage = Scram.authMessage(bare(), serverFirst, withoutProof);
            byte[] clientKey = Scram.clientKey(saltedPassword);
            byte[] proof = Scram.clientProof(clientKey, authMessage);
            Arrays.fill(clientKey, (byte) 0);
            serverKey = Scram.serverKey(saltedPassword);
            return withoutProof + ",p=" + Base64.getEncoder().encodeToString(proof);
        }

        /**
         * Checks the server's {@code server-final-message}: its signature proves it holds the verifier, so this is the
         * server the credentials were made for.
         *
         * @throws EngineException if it is not
         */
        public void verify(String serverFinal) {
            if (authMessage == null) {
                throw new IllegalStateException("verify before respond");
            }
            byte[] signature;
            try {
                signature = Base64.getDecoder().decode(ScramMessages.attributes(serverFinal, "v", "server-final-message")
                        .get('v'));
            } catch (IllegalArgumentException e) {
                throw new EngineException("authentication failed: the server's answer is malformed");
            }
            boolean ok = Crypto.same(Scram.serverSignature(serverKey, authMessage), signature);
            Arrays.fill(serverKey, (byte) 0);
            if (!ok) {
                throw new EngineException("authentication failed: the server did not prove it holds the verifier");
            }
        }
    }
}
