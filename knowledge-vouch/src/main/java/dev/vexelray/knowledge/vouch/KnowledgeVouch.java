package dev.vexelray.knowledge.vouch;

import dev.vexelray.runtime.spi.Vouch;

import java.util.Set;

/**
 * The engine's handles, vouched for to the runtime's processor (slice 5's G7, ruled 2026-12-17): what the
 * {@code Sessions} daemon hands the query job and what the job hands back, each on a {@code @Local} topic.
 *
 * <ul>
 *   <li><b>{@code Txn}</b>, the session's open transaction. A transaction is used by one thread at a time: the daemon
 *       sends it with the query and marks it busy, refuses any other request for it until the job's reply, and touches
 *       it again only after. A session that ends meanwhile leaves it to the reply to close.</li>
 *   <li><b>{@code Rel}</b>, the query's plan IR, decoded on the daemon's thread and never changed after.</li>
 *   <li><b>{@code QueryResult}</b>, what the query gave, made by the job and read by the daemon after.</li>
 *   <li><b>{@code PriorityWork}</b>, a priority transaction's begin or write (slice 6): the transaction and the call.
 *       The daemon sends it to a job and holds back every other request for the transaction until the job's reply.</li>
 *   <li><b>{@code WorkList}</b>, embedding work handed out (slice 6): the answer to a client, made by the job, which keeps
 *       nothing of it, and only sent on by the daemon.</li>
 * </ul>
 *
 * <p>A handle, never a value: accepted in a request or a reply, and still refused as state a part keeps.
 */
public final class KnowledgeVouch implements Vouch {

    @Override
    public Set<String> handles() {
        return Set.of("dev.vexelray.knowledge.api.Txn", "dev.vexelray.knowledge.api.query.Rel",
                "dev.vexelray.knowledge.api.query.QueryResult", "dev.vexelray.knowledge.runtime.PriorityWork",
                "dev.vexelray.knowledge.wire.WorkList");
    }
}
