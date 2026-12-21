package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A credential's verifier: {@code ScramVerifier}, made by the client, so no secret crosses (M6, A-8).
 */
@IntrabufMessage(name = "knowledge.wire.VerifierSpec", compat = Compat.FULL)
public record VerifierSpec(byte[] salt, int iterations, byte[] storedKey, byte[] serverKey) {
}
