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

    /**
     * How a hop reads one label's edges at a node, in one direction (slice 3 plan §7.5): an adjacency path. Offered to
     * the {@link Planner.Chooser} like a scan's paths, so each alternative can be forced.
     */
    sealed interface Adjacency extends Path {
    }

    /** Out along a reference: the node's own column, the far node looked up by ID. */
    record ByColumn(String column) implements Adjacency {
    }

    /** The rows of the edge (or referring) table whose {@code index}, a reverse index, equals the node's ID. */
    record ByReverseIndex(String index) implements Adjacency {
    }

    /** A co-located edge table's rows under the node: its out-edges, one range. */
    record BySubtree() implements Adjacency {
    }

    /** How a nearest-neighbour search finds its candidates (slice 4 plan §7.7): flat, for now, two ways. */
    sealed interface VectorPath extends Path {
    }

    /** Each row of the input, its entity's vector looked up by key: any input. */
    record FlatInput() implements VectorPath {
    }

    /**
     * Every vector of the space's table for the entity type, in storage order, each entity looked up by ID and the
     * input's predicate applied whole: for an input that is a filtered scan of that type.
     */
    record FlatSpace() implements VectorPath {
    }

    /**
     * The space's vector index for {@code metric}, of plugin kind {@code kind} (slice 4 plan §7.5, architecture.md
     * §10): up to {@code beam} entities that pass the input's predicate, the first max(2·want, 64) of them re-scored
     * exactly in the query's mode, with the tail scored flat. For a mode other than the metric, {@code want} is an
     * over-fetch of {@code k}. Fewer than {@code k} rows, or no index at the snapshot, falls back to {@link FlatInput}.
     *
     * @param label how {@code EXPLAIN} names it, as its plugin says: {@code hnsw cosine ef 128}
     */
    record IndexSearch(String kind, dev.vexelray.knowledge.api.vector.ScoreMode metric, int beam, long want,
                       String label) implements VectorPath {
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
     * One label of a hop in one direction.
     *
     * @param label      the label's name in the graph
     * @param out        whether it is followed from source to target
     * @param table      the edge table, or the table holding the reference
     * @param reference  whether the label is a reference column, not an edge table
     * @param near       the column naming the node the hop starts from: for a reference followed out, none
     *                   ({@code null}), the node itself holding it
     * @param far        the column naming the far node: for a reference followed in, none ({@code null}), the referring
     *                   row being the far node
     * @param farTable   the far node's table
     * @param skipLoops  whether to skip an edge whose other end is the node too: the in-leg of a label that a
     *                   {@code BOTH} hop also follows out, so a self-loop counts once
     * @param path       how its edges are read
     * @param candidates every path it could have read by; {@code path} is one of them
     */
    record Leg(String label, boolean out, Catalog.Table table, boolean reference, String near, String far,
               Catalog.Table farTable, boolean skipLoops, Adjacency path, long cost, List<Candidate> candidates) {
    }

    /**
     * One hop (slice 3 plan §7.6): per input row, each leg's edges at its {@code source} node, in leg order, the far
     * node looked up once per ID per query and bound as {@code nodeAs}, the edge's row as {@code edgeAs} if bound. A
     * left hop keeps a row with no edge, binding nulls.
     */
    record Expand(Physical input, String source, String graph, List<Leg> legs, String edgeAs, String nodeAs,
                  Rel.JoinKind kind, Map<String, Shape> scope) implements Physical {
    }

    /**
     * Variable-length reach (slice 3 plan §7.6): per input row, breadth first from its {@code source} node along the
     * legs, depth by depth to {@code max}, each node expanded at most once; a row per node first reached at a depth in
     * {@code [min, max]}, bound as {@code nodeAs}, with its depth as the one column of {@code depthAs} if bound.
     */
    record Reach(Physical input, String source, String graph, List<Leg> legs, int min, int max, String nodeAs,
                 String depthAs, Map<String, Shape> scope) implements Physical {
    }

    /** The first row of each distinct key tuple of {@code input}, in input order; nulls equal, as a grouping has them. */
    record Distinct(Physical input, List<Expr> keys, List<Compiled> compiled) implements Physical {
        @Override
        public Map<String, Shape> scope() {
            return input.scope();
        }
    }

    /**
     * The {@code k} best rows of {@code input} by the score of {@code source}'s vector in {@code space} (resolved at
     * the snapshot) against {@code query} (slice 4 plan §7.7): best first, equal scores by entity ID, then as they
     * came; rows with no vector or no score left out. The score is bound as {@code scoreAs} if it is not null.
     *
     * @param vectors    the space's vector table for the source's entity type
     * @param candidates every path it could have read by; {@code path} is one of them
     */
    record Nearest(Physical input, String source, dev.vexelray.knowledge.api.EmbeddingDef space,
                   Catalog.Table vectors, dev.vexelray.knowledge.api.vector.ScoreMode mode,
                   dev.vexelray.knowledge.api.vector.Vec query, long k, String scoreAs, VectorPath path, long cost,
                   List<Candidate> candidates, Map<String, Shape> scope) implements Physical {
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
