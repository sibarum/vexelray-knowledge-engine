package dev.vexelray.knowledge.auth;

import java.nio.charset.StandardCharsets;

/**
 * SCRAM-SHA-256's arithmetic (RFC 5802 §3, RFC 7677), at both ends (M6, A-8). The exchange's messages and their
 * parsing are W4's. This is what each end computes from them:
 *
 * <ul>
 *   <li>the client, from the password: the salted password once per connect, then its proof for each exchange;</li>
 *   <li>the server, from the stored verifier ({@link #storedKey}, {@link #serverKey}): whether a proof is right, and its
 *       own signature, which proves to the client that the server held the verifier.</li>
 * </ul>
 *
 * The password and the salted password never leave the client; the server stores only {@code StoredKey} and
 * {@code ServerKey}, from which no proof can be made.
 */
public final class Scram {

    private Scram() {
    }

    /** {@code SaltedPassword := Hi(Normalize(password), salt, i)}. Normalising the password is the caller's. */
    public static byte[] saltedPassword(char[] password, byte[] salt, int iterations) {
        return Crypto.pbkdf2Sha256(password, salt, iterations, Crypto.LENGTH);
    }

    /** {@code ClientKey := HMAC(SaltedPassword, "Client Key")}. */
    public static byte[] clientKey(byte[] saltedPassword) {
        return Crypto.hmacSha256(saltedPassword, ascii("Client Key"));
    }

    /** {@code StoredKey := H(ClientKey)}: what the server stores to check a proof. */
    public static byte[] storedKey(byte[] clientKey) {
        return Crypto.sha256(clientKey);
    }

    /** {@code ServerKey := HMAC(SaltedPassword, "Server Key")}: what the server stores to sign. */
    public static byte[] serverKey(byte[] saltedPassword) {
        return Crypto.hmacSha256(saltedPassword, ascii("Server Key"));
    }

    /** {@code ClientProof := ClientKey XOR HMAC(StoredKey, AuthMessage)}. */
    public static byte[] clientProof(byte[] clientKey, String authMessage) {
        return Crypto.xor(clientKey, Crypto.hmacSha256(storedKey(clientKey), utf8(authMessage)));
    }

    /**
     * Whether {@code proof} proves the password whose {@code storedKey} the server holds: the client key it recovers,
     * {@code proof XOR HMAC(StoredKey, AuthMessage)}, hashes to the stored key. Compared in constant time.
     */
    public static boolean verify(byte[] storedKey, String authMessage, byte[] proof) {
        if (proof.length != Crypto.LENGTH) {
            return false;
        }
        byte[] clientKey = Crypto.xor(proof, Crypto.hmacSha256(storedKey, utf8(authMessage)));
        return Crypto.same(Crypto.sha256(clientKey), storedKey);
    }

    /** {@code ServerSignature := HMAC(ServerKey, AuthMessage)}. */
    public static byte[] serverSignature(byte[] serverKey, String authMessage) {
        return Crypto.hmacSha256(serverKey, utf8(authMessage));
    }

    /**
     * {@code AuthMessage := client-first-message-bare + "," + server-first-message + "," +
     * client-final-message-without-proof}.
     */
    public static String authMessage(String clientFirstBare, String serverFirst, String clientFinalWithoutProof) {
        return clientFirstBare + "," + serverFirst + "," + clientFinalWithoutProof;
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
