package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;

/**
 * What {@link QueryJob} gives back to {@link Sessions} (slice 5's G7): the query's result, or its refusal, with the
 * transaction it ran in, which is the session's again from here.
 *
 * @param peer    the client that asked
 * @param id      its request's number
 * @param txn     the transaction's number in the session
 * @param cursor  the cursor the result is paged on
 * @param page    rows per page
 * @param handle  the transaction, handed back
 * @param result  what the query gave, or {@code null} when refused
 * @param refused why it failed, as the client is told, or {@code null}
 */
public record QueryRan(Peer peer, long id, long txn, long cursor, int page, Txn handle, QueryResult result,
                       Refused refused) {

    /** Within the runtime, never across a link. Marked, so an entry in another module knows its kind. */
    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<QueryRan> TOPIC = Topic.edge(QueryRan.class);
}
