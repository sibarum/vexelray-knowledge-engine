package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.WorkList;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;

/**
 * What {@link TakeJob} gives back to {@link Sessions}: the client's answer, one of the two.
 *
 * @param peer    the client that asked
 * @param work    what was handed out, or {@code null} when refused
 * @param refused why nothing was, or {@code null}
 */
public record TakeRan(Peer peer, WorkList work, Refused refused) {

    /** Within the runtime, never across a link. Marked, so an entry in another module knows its kind. */
    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<TakeRan> TOPIC = Topic.edge(TakeRan.class);
}
