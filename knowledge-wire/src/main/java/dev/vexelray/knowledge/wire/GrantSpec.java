package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A grant: {@code Grant}; {@code column} is null for the whole table (M6, A-4).
 */
@IntrabufMessage(name = "knowledge.wire.GrantSpec", compat = Compat.FULL)
public record GrantSpec(String role, String table, String column, String action) {
}
