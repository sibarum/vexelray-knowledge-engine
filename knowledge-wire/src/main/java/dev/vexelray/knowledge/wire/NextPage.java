package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The next page of an open cursor, of at most {@code page} rows. Answered with a {@link Page}.
 */
@IntrabufMessage(name = "knowledge.wire.NextPage", compat = Compat.BACKWARD)
public record NextPage(@IdempotencyKey long id, @Deadline long within, long cursor, int page) {

    public static final Topic<NextPage> TOPIC = Topic.edge(NextPage.class);
}
