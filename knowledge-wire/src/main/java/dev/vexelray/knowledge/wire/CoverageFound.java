package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** The answer to {@link AskCoverage}: {@code CoverageInfo}. */
@IntrabufMessage(name = "knowledge.wire.CoverageFound", compat = Compat.FULL)
public record CoverageFound(@IdempotencyKey long id, String space, Stamp covered, Stamp position, int pending,
                            boolean scanning) {

    public static final Topic<CoverageFound> TOPIC = Topic.edge(CoverageFound.class);
}
