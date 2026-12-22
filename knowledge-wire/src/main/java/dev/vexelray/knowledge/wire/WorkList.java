package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * The answer to {@link TakeWork}: what was handed out, the longest without its vector first. It may be fewer than asked
 * for: it stops once the sources pass {@link Wire#PAGE_BYTES}, as a page does, so that it fits a frame.
 */
@IntrabufMessage(name = "knowledge.wire.WorkList", compat = Compat.FULL)
public record WorkList(@IdempotencyKey long id, @Field(nonNull = true) List<WorkSpec> work) {

    public static final Topic<WorkList> TOPIC = Topic.edge(WorkList.class);
}
