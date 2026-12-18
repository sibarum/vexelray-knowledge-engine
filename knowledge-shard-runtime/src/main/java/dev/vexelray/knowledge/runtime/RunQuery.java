package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;

/**
 * A client's query, handed by {@link Sessions} to {@link QueryJob} on the job pool (slice 5's G7): the session's open
 * transaction and the decoded plan, which the engine vouches for as handles ({@code knowledge-vouch}). {@code Sessions}
 * marks the transaction busy until {@link QueryRan} comes back, so one thread at a time uses it.
 *
 * @param peer   the client that asked
 * @param id     its request's number, which the answer carries
 * @param txn    the transaction's number in the session
 * @param cursor the cursor the result is paged on
 * @param page   rows per page
 * @param handle the transaction itself
 * @param ir     the plan
 */
public record RunQuery(Peer peer, long id, long txn, long cursor, int page, Txn handle, Rel ir) {

    /** On the job pool, never across a link. Marked, so an entry in another module knows its kind. */
    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<RunQuery> TOPIC = Topic.edge(RunQuery.class);
}
