package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * What is known of a token: {@code TokenInfo}, never its secret (M6, A-9).
 */
@IntrabufMessage(name = "knowledge.wire.TokenSpec", compat = Compat.FULL)
public record TokenSpec(String id, String role, long createdMicros, long expiresMicros) {
}
