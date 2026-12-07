package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * What a query did: {@code AuditRecord}.
 */
@IntrabufMessage(name = "knowledge.wire.AuditSpec", compat = Compat.FULL)
public record AuditSpec(String query, Stamp snapshot, PlanSpec plan, @Field(nonNull = true) List<String> indexes,
                        @Field(nonNull = true) List<OperatorSpec> operators, long rows, long nanos, long adjacencyReads,
                        @Field(nonNull = true) List<String> vectors) {
}
