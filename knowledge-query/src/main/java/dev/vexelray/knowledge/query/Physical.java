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
