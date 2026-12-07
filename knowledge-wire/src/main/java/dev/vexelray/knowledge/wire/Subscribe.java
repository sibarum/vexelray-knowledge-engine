package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * Opens feed {@code feed}, numbered by the client, of the changes to {@code tables} (every table if empty)
 * committed after {@code from}, first with the rows at {@code from} if {@code snapshot} (C-8). Answered with
 * {@link Done}, then the feed's {@link Changes}, {@link Watermark}s and perhaps a {@link FeedLost}.
 */
@IntrabufMessage(name = "knowledge.wire.Subscribe", compat = Compat.BACKWARD)
public record Subscribe(@IdempotencyKey long id, @Deadline long within, long feed,
                        @Field(nonNull = true) List<String> tables, Stamp from, boolean snapshot) {

    public static final Topic<Subscribe> TOPIC = Topic.edge(Subscribe.class);
}
