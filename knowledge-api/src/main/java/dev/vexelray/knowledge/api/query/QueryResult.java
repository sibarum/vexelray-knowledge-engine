package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;

import java.util.List;
import java.util.Map;

/**
 * What an untyped query ({@code Txn.query(Rel)}) returns: rows of named, typed columns. A query whose result is
 * entities of one table (no projection) also gives each row's entity ID; the entities its fetch paths reached are in
 * {@code fetched}, by ID, as stored rows of their tables. A query over several sources (a join, a follow) gives
 * each source's columns as {@code <source>.<column>}, an entity source's ID first as {@code <source>.id}; a
 * source a left join or follow found nothing for is all nulls.
 *
 * @param columns the output columns' names
 * @param types   their types
 * @param rows    the rows, in the query's order (any order without a sort)
 * @param ids     each row's entity ID, if the rows are entities; else empty
 * @param fetched the entities fetched alongside, by ID
 * @param audit   what the query did
 */
public record QueryResult(List<String> columns, List<ColumnType> types, List<Row> rows, List<Id> ids,
                          Map<Id, Row> fetched, AuditRecord audit) {

    public QueryResult {
        columns = List.copyOf(columns);
        types = List.copyOf(types);
        rows = List.copyOf(rows);
        ids = List.copyOf(ids);
        fetched = Map.copyOf(fetched);
    }
}
