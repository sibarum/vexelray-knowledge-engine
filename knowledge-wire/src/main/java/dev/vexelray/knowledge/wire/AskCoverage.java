package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** Asks how far the asynchronous version {@code space} is filled ({@code Engine.coverage}, slice 6). Answered with {@link CoverageFound}. */
@IntrabufMessage(name = "knowledge.wire.AskCoverage", compat = Compat.BACKWARD)
public record AskCoverage(@IdempotencyKey long id, @Deadline long within, String space) {

    public static final Topic<AskCoverage> TOPIC = Topic.edge(AskCoverage.class);
}
