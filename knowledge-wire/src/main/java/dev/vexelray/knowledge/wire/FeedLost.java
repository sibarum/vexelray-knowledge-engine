package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Feed {@code feed} fell behind and was ended (C-9); resubscribe from {@code last}, its last watermark.
 */
@IntrabufMessage(name = "knowledge.wire.FeedLost", compat = Compat.FULL)
public record FeedLost(@IdempotencyKey long seq, long feed, Stamp last) {

    public static final Topic<FeedLost> TOPIC = Topic.edge(FeedLost.class);
}
