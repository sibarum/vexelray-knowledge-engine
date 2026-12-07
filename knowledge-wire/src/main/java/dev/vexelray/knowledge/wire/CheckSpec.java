package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A check constraint: {@code CheckDef}, its expression as text.
 */
@IntrabufMessage(name = "knowledge.wire.CheckSpec", compat = Compat.FULL)
public record CheckSpec(String name, String expr) {
}
