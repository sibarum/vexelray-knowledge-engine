package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.runtime.api.Job;

/**
 * A client's query, run on the runtime's job pool rather than on the {@link Sessions} thread (slice 5's G7, ruled
 * 2026-12-17), so a long one holds up no other session. It reads in the session's transaction, handed over in
 * {@link RunQuery} and handed back in {@link QueryRan}; what the engine refuses is the reply's refusal, as the client is
 * told it.
 */
@Job
public final class QueryJob {

    public QueryJob() {
    }

    public QueryRan run(RunQuery q) {
        try {
            return new QueryRan(q.peer(), q.id(), q.txn(), q.cursor(), q.page(), q.handle(),
                    q.handle().query(q.ir()), null);
        } catch (RuntimeException e) {
            return new QueryRan(q.peer(), q.id(), q.txn(), q.cursor(), q.page(), q.handle(), null,
                    Specs.refused(q.id(), e));
        }
    }
}
