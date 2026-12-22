package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * How a commit ended: {@code Outcome}. Its kind is {@code committed} (at {@code at}), {@code conflict} (the
 * rows, the winner at {@code at}), {@code claimed} (the rows, since {@code at}), {@code stale} (the rows),
 * {@code deadline}, {@code constraint} or {@code duplicate} (the original's).
 */
@IntrabufMessage(name = "knowledge.wire.OutcomeSpec", compat = Compat.FULL)
public record OutcomeSpec(String kind, Stamp at, @Field(nonNull = true) List<String> rows, String constraint,
                          OutcomeSpec original) {
}
