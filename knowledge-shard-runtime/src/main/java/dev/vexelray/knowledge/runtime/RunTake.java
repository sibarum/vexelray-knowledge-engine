package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;

/**
 * A client's request for embedding work, handed by {@link Sessions} to {@link TakeJob} on the job pool (slice 6 plan
 * §6.8).
 *
 * @param peer  the client that asked
 * @param id    its request's number
 * @param role  the session's role
 * @param space the version to embed for
 * @param n     the most entities it wants
 */
public record RunTake(Peer peer, long id, String role, String space, int n) {

    /** Within the runtime, never across a link. Marked, so an entry in another module knows its kind. */
    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<RunTake> TOPIC = Topic.edge(RunTake.class);
}
