package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.expr.Compiled;
import dev.vexelray.knowledge.txn.Catalog;

import java.util.List;
import java.util.Map;

/**
 * A physical plan (slice 2 plan §7.9): what the executor runs, every name resolved, every expression compiled, every
 * scan given its access path. Each node knows the sources it binds for the nodes above it ({@link #scope}).
 */
public sealed interface Physical {

    /** The sources a row of this node holds, by name. */
    Map<String, Shape> scope();

    /** How an access reads its table. */
    sealed interface Path {
    }

    /** Every row, in storage-key order. */
    record TableScan() implements Path {
    }

    /** The row with one ID; none if {@code id} is null. */
    record IdLookup(Id id) implements Path {
    }

    /** The rows in the subtree under an entity, one range; none if {@code ancestor} is null. */
    record UnderScan(Id ancestor) implements Path {
    }

    /** The rows whose entries in a public index fall in a range. */
    record IndexScan(String index, KeyRange range) implements Path {
    }

    /** A way the planner could read a table, and its estimated cost. */
    record Candidate(Path path, long cost) {
    }

    /**
     * Reads a table by one path, keeping the rows where {@code predicate} holds. The path is chosen for the predicate,
     * which is applied whole to what it reads, so a path need only cover the rows the predicate wants.
     *
     * @param predicate  the filter pushed down to it, or {@code null}
     * @param residual   the predicate compiled, or {@code null}
     * @param candidates every path it could have read by; {@code path} is one of them
     */
    record Access(Catalog.Table table, String as, Path path, long cost, Expr predicate, Compiled residual,
                  List<Candidate> candidates, Map<String, Shape> scope) implements Physical {
    }

    /** The rows of {@code input} where the predicate holds. */
    record Filter(Physical input, Expr predicate, Compiled compiled) implements Physical {
        @Override
        public Map<String, Shape> scope() {
            return input.scope();
        }
    }

    /** One row of the outputs per row of {@code input}, bound as {@code as}. */
    record Project(Physical input, List<Rel.Named> outputs, List<Compiled> compiled, String as,
                   Map<String, Shape> scope) implements Physical {
    }

    /**
     * The rows of {@code input} in key order; only the first {@code topK} if it is not negative (a sort under a
     * limit), so at most that many are held.
     */
    record Sort(Physical input, List<Rel.SortKey> keys, List<Compiled> compiled, long topK) implements Physical {
        @Override
        public Map<String, Shape> scope() {
            return input.scope();
        }
    }

    /** At most {@code count} rows of {@code input} after skipping {@code offset}. */
    record Limit(Physical input, long count, long offset) implements Physical {
        @Override
        public Map<String, Shape> scope() {
            return input.scope();
        }
    }

    /**
     * An equi-join by hashing (slice 2 plan §7.9): the rows of the build side are hashed on their keys, and each row
     * of the other side probes them. Keys compare as {@code =} does, each pair as {@code keyTypes} promotes it; a null
     * key matches nothing. The rest of {@code on}, the residual, is applied to each pair. A left join builds the right
     * side and keeps each left row that matches nothing, with the right sources null.
     *
     * @param buildLeft whether the left side is hashed (only for an inner join, when it is estimated smaller)
     */
    record HashJoin(Rel.JoinKind kind, Physical left, Physical right, List<Compiled> leftKeys,
                    List<Compiled> rightKeys, List<dev.vexelray.knowledge.api.ColumnType> keyTypes, Expr on,
                    Compiled residual, boolean buildLeft, Map<String, Shape> scope) implements Physical {
    }

    /**
     * A join along a reference: each row's {@code source}.{@code column} entity, looked up by ID, bound as {@code as};
     * an inner follow drops a row whose reference is null.
     */
    record Follow(Physical input, String source, String column, Catalog.Table target, String as, Rel.JoinKind kind,
                  Map<String, Shape> scope) implements Physical {
    }

    /**
     * The rows whose {@code source} entity has ({@code with}) or has not the extension; with it, the extension's row
     * is bound as {@code as}. Looked up by the base's key, which the extension's row shares.
     */
    record Extension(Physical input, String source, Catalog.Table extension, String as, boolean with,
                     Map<String, Shape> scope) implements Physical {
    }

    /**
     * One row per distinct key tuple of {@code input} (nulls group together), the keys then the aggregates, bound as
     * {@code as}. With no keys, one row even over no input.
     */
    record Group(Physical input, List<Rel.Named> keys, List<Compiled> keyCompiled, List<Rel.Agg> aggregates,
                 List<Compiled> args, String as, Map<String, Shape> scope) implements Physical {
    }

    /**
     * One step of a fetch path: from {@code source}, the reference columns to follow, and the table each one reaches.
     */
    record FetchPath(String source, List<String> references, List<Catalog.Table> tables) {
    }

    /** The rows of {@code input}; the entities the paths reach from the final rows are loaded after them. */
    record Fetch(Physical input, List<FetchPath> paths) implements Physical {
        @Override
        public Map<String, Shape> scope() {
            return input.scope();
        }
    }
}
