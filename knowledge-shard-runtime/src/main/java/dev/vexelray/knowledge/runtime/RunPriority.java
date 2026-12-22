package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;

/**
 * A priority transaction's call, handed by {@link Sessions} to {@link PriorityJob} on the job pool
 * (slice 6 plan §6.8).
 *
 * @param peer the client that asked
 * @param id   its request's number, which the answer carries
 * @param txn  the transaction's number in the session
 * @param work the call
 */
public record RunPriority(Peer peer, long id, long txn, PriorityWork work) {

    /** Within the runtime, never across a link. Marked, so an entry in another module knows its kind. */
    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<RunPriority> TOPIC = Topic.edge(RunPriority.class);
}
