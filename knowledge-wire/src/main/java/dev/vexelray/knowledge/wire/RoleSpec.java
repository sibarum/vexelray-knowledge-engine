package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * A role: {@code Role}, its privileges by name (M6).
 */
@IntrabufMessage(name = "knowledge.wire.RoleSpec", compat = Compat.FULL)
public record RoleSpec(String name, boolean login, boolean locked,
                       @Field(nonNull = true) List<String> privileges, int streamInflight, int sessionsMax) {
}
