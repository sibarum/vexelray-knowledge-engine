package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A physical plan as data: {@code Plan}.
 */
@IntrabufMessage(name = "knowledge.wire.PlanSpec", compat = Compat.FULL)
public record PlanSpec(String operator, String detail, long cost, @Field(nonNull = true) List<PlanSpec> inputs) {
}
