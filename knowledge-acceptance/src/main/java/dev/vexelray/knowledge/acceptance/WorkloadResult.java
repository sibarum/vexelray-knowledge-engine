package dev.vexelray.knowledge.acceptance;

import dev.vexelray.runtime.api.TopicKind;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * How a workload phase ended, sent up to the acceptance server, which prints it and ends with it (slice R plan §6.5).
 * A state: one phase per run of the runtime.
 *
 * @param part  the workload part ({@code things}, {@code entities}, {@code vectors} or {@code kill})
 * @param phase the phase ({@code 1} to {@code 3}, or {@code verify})
 * @param ok    whether every check held
 * @param text  what the phase found, or why it failed
 */
@IntrabufMessage(name = "acceptance.WorkloadResult", compat = Compat.FULL)
public record WorkloadResult(String part, String phase, boolean ok, String text) {

    @TopicKind(TopicKind.Kind.STATE)
    public static final Topic<WorkloadResult> TOPIC = Topic.state(WorkloadResult.class);
}
