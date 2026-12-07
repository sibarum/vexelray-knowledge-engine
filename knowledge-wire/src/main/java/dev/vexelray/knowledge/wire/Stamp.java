package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A hybrid-logical timestamp: {@code Timestamp}'s two parts.
 */
@IntrabufMessage(name = "knowledge.wire.Stamp", compat = Compat.FULL)
public record Stamp(long wallMicros, int logical) {
}
