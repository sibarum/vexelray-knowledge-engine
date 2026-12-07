package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * What one operator of a query did: {@code AuditRecord.OperatorStats}.
 */
@IntrabufMessage(name = "knowledge.wire.OperatorSpec", compat = Compat.FULL)
public record OperatorSpec(String operator, long rows, long nanos) {
}
