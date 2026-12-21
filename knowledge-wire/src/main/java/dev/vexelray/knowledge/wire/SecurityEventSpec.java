package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * One record of the security audit: {@code SecurityEvent} (M6 plan A-14). {@code peer} is null while the runtime does
 * not tell a peer's address (G2).
 */
@IntrabufMessage(name = "knowledge.wire.SecurityEventSpec", compat = Compat.FULL)
public record SecurityEventSpec(Stamp at, String role, String peer, String event, String detail) {
}
