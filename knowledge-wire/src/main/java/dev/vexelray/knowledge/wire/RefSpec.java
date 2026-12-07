package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A reference column: {@code RefDef}, its delete rule as {@code DeleteRule.code()}.
 */
@IntrabufMessage(name = "knowledge.wire.RefSpec", compat = Compat.FULL)
public record RefSpec(String column, String target, int onDelete) {
}
