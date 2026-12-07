package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * One commit's changes in feed {@code feed}, together, in commit-timestamp order across the feed.
 */
@IntrabufMessage(name = "knowledge.wire.Changes", compat = Compat.FULL)
public record Changes(@IdempotencyKey long seq, long feed, Stamp commitTs,
                      @Field(nonNull = true) List<ChangeSpec> changes) {

    public static final Topic<Changes> TOPIC = Topic.edge(Changes.class);
}
