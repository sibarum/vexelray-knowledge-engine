package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/** The answer to {@link ReadAudit}: its records, oldest first. */
@IntrabufMessage(name = "knowledge.wire.Audited", compat = Compat.FULL)
public record Audited(@IdempotencyKey long id, @Field(nonNull = true) List<SecurityEventSpec> events) {

    public static final Topic<Audited> TOPIC = Topic.edge(Audited.class);
}
