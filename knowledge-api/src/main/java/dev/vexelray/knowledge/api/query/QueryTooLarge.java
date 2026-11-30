package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.EngineException;

/**
 * A query whose sort or aggregate would hold more rows in memory than {@code query.maxRows} (slice 2 plan §4). Sorts
 * and aggregates do not spill to disk yet.
 */
public final class QueryTooLarge extends EngineException {

    public QueryTooLarge(String message) {
        super(message);
    }
}
