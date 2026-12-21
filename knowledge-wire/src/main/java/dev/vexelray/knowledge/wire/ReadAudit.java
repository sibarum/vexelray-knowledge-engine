package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A read of the security audit from {@code from} up to {@code to} (M6 plan A-14, §6.3), which needs
 * {@code AUDIT_READ}. Answered with {@link Audited}.
 */
@IntrabufMessage(name = "knowledge.wire.ReadAudit", compat = Compat.BACKWARD)
public record ReadAudit(@IdempotencyKey long id, @Deadline long within, Stamp from, Stamp to) {

    public static final Topic<ReadAudit> TOPIC = Topic.edge(ReadAudit.class);
}
