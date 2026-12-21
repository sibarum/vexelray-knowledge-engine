package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * A row policy: {@code Policy}, its predicates as text (M6, A-6).
 */
@IntrabufMessage(name = "knowledge.wire.PolicySpec", compat = Compat.FULL)
public record PolicySpec(String table, String name, String action, String using, String check,
                         @Field(nonNull = true) List<String> roles) {
}
