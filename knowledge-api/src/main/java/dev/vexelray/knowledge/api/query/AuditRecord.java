package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.Timestamp;

import java.util.List;

/**
 * What a query did (architecture.md §11.5, slice 2 plan §7.9): the query as given, the snapshot it read, the plan it
 * ran, the indexes it read, and each operator's rows and time. Every query result carries one, and the engine passes
 * each to its {@link AuditSink}, if it has one. Not stored yet.
 *
 * @param query     the query, in the IR's text form
 * @param snapshot  the statement's snapshot
 * @param plan      the physical plan as run
 * @param indexes   the indexes it read, by name
 * @param operators each operator's rows and time, in the plan's pre-order (a node, then its inputs)
 * @param rows      the rows it returned
 * @param nanos     how long it ran, planning included
 */
public record AuditRecord(String query, Timestamp snapshot, Plan plan, List<String> indexes,
                          List<OperatorStats> operators, long rows, long nanos) {

    public AuditRecord {
        indexes = List.copyOf(indexes);
        operators = List.copyOf(operators);
    }

    /**
     * One operator's work.
     *
     * @param operator what it is, as in the plan
     * @param rows     the rows it produced
     * @param nanos    the time spent producing them, its inputs' included
     */
    public record OperatorStats(String operator, long rows, long nanos) {
    }
}
