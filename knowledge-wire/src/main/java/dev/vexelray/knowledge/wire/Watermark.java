package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * No change at or below {@code at} is still to come in feed {@code feed}. Watermarks only rise.
 */
@IntrabufMessage(name = "knowledge.wire.Watermark", compat = Compat.FULL)
public record Watermark(@IdempotencyKey long seq, long feed, Stamp at) {

    public static final Topic<Watermark> TOPIC = Topic.edge(Watermark.class);
}
