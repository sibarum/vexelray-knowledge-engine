package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Opens cursor {@code cursor} over an index's entries in a range: {@code Txn.scanIndex}. Answered with its first
 * {@link Page}.
 */
@IntrabufMessage(name = "knowledge.wire.ScanIndex", compat = Compat.BACKWARD)
public record ScanIndex(@IdempotencyKey long id, @Deadline long within, long txn, long cursor, int page,
                        String index, RangeSpec range) {

    public static final Topic<ScanIndex> TOPIC = Topic.edge(ScanIndex.class);
}
