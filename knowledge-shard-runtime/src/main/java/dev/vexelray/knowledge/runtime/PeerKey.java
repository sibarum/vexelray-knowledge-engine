package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.auth.Crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.UUID;

/**
 * The key a shard's replicas share (slice 7 plan N-14), and what each proves with it: a message authentication code over
 * both sides' nonces, numbers and formings, so a proof seen on one link is of no use on another. The two sides' proofs
 * are over different text, so neither can be sent back as the other.
 */
final class PeerKey {

    /** The fewest characters a key has: 32, as many as 16 random bytes take in hex. */
    static final int LEAST = 32;
    static final int NONCE = 32;

    private final byte[] key;

    PeerKey(String text) {
        String k = text.strip();
        if (k.length() < LEAST) {
            throw new IllegalStateException("the key in knowledge.replica.key.file has " + k.length()
                    + " characters; it needs " + LEAST + " or more, random, and the same in every replica's file");
        }
        key = k.getBytes(StandardCharsets.UTF_8);
    }

    static PeerKey read(String file) {
        try {
            return new PeerKey(Files.readString(Path.of(file)));
        } catch (IOException e) {
            throw new IllegalStateException("could not read knowledge.replica.key.file, " + file + ": " + e, e);
        }
    }

    /** One side of a link: which replica of which forming, and its nonce, which is of the other side's making. */
    record Side(UUID forming, int number, byte[] nonce) {
        Side {
            nonce = nonce == null ? new byte[0] : nonce;
        }

        private String text() {
            return forming + "|" + number + "|" + HexFormat.of().formatHex(nonce);
        }
    }

    /** What the side that opened the link proves, or the one that was called. */
    byte[] proof(boolean opened, Side opener, Side called) {
        String text = "knowledge replicas|" + (opened ? "opened" : "called") + "|" + opener.text() + "|" + called.text();
        return Crypto.hmacSha256(key, text.getBytes(StandardCharsets.UTF_8));
    }

    boolean proves(byte[] proof, boolean opened, Side opener, Side called) {
        // What comes from the other side may be anything, so nothing of it may fail here: that would end the replica.
        return proof != null && called.nonce().length == NONCE && opener.nonce().length == NONCE && Crypto.same(proof, proof(opened, opener, called));
    }
}
