package dev.vexelray.knowledge.api.query;

import java.util.List;

/**
 * A relational node of the plan IR (slice 2 plan §7.8): a query is a tree of these over {@link Expr}s. Each node
 * produces rows; the names a node binds ({@code as}) are what {@link Expr.Col#source()} refers to above it.
 *
 * <p>This is the query as a client states it, plain data. The analyser resolves its names against the catalog at
 * the query's snapshot, and the planner chooses how to run it; neither trusts it.
 */
public sealed interface Rel {

    /** Every entity of a type, bound as {@code as}. */
    record Scan(String type, String as) implements Rel {
        public Scan {
            checkName("type", type);
            checkName("source", as);
        }
    }

    /** The entities of a type under an ancestor (architecture.md §3.3): one range scan. {@code ancestor} is an ID. */
    record Under(String type, String as, Expr ancestor) implements Rel {
        public Under {
            checkName("type", type);
            checkName("source", as);
            nonNull(ancestor);
        }
    }

    /** The rows of {@code input} whose {@code source} entity has the extension, its fields bound as {@code as}. */
    record With(Rel input, String source, String extension, String as) implements Rel {
        public With {
            nonNull(input);
            checkName("source", source);
            checkName("extension", extension);
            checkName("source", as);
        }
    }

    /** The rows of {@code input} whose {@code source} entity does not have the extension. */
    record Without(Rel input, String source, String extension) implements Rel {
        public Without {
            nonNull(input);
            checkName("source", source);
            checkName("extension", extension);
        }
    }

    /** The rows of {@code input} where {@code predicate} is true. */
    record Filter(Rel input, Expr predicate) implements Rel {
        public Filter {
            nonNull(input, predicate);
        }
    }

    /** A named output column. */
    record Named(String name, Expr expr) {
        public Named {
            checkName("output", name);
            nonNull(expr);
        }
    }

    /** One row per row of {@code input}, of the named expressions, bound as {@code as}. */
    record Project(Rel input, List<Named> outputs, String as) implements Rel {
        public Project {
            nonNull(input);
            outputs = List.copyOf(outputs);
            if (outputs.isEmpty()) {
                throw new IllegalArgumentException("a projection of nothing");
            }
            checkName("source", as);
        }
    }

    enum JoinKind { INNER, LEFT }

    /** Rows of {@code left} and {@code right} where {@code on} is true; a left join keeps unmatched left rows. */
    record Join(JoinKind kind, Rel left, Rel right, Expr on) implements Rel {
        public Join {
            nonNull(kind, left, right, on);
        }
    }

    /** A join along a reference: each row's {@code source}.{@code reference} entity, bound as {@code as}. */
    record Follow(Rel input, String source, String reference, String as, JoinKind kind) implements Rel {
        public Follow {
            nonNull(input, kind);
            checkName("source", source);
            checkName("column", reference);
            checkName("source", as);
        }
    }

    enum AggFn { COUNT, SUM, MIN, MAX, AVG }

    /** An aggregate output: {@code fn} over {@code arg}, or {@code count} of rows when {@code arg} is null. */
    record Agg(String name, AggFn fn, Expr arg) {
        public Agg {
            checkName("output", name);
            nonNull(fn);
            if (arg == null && fn != AggFn.COUNT) {
                throw new IllegalArgumentException(fn + " without an argument");
            }
        }
    }

    /** One row per distinct {@code keys}, with the aggregates over its group, bound as {@code as}. */
    record GroupBy(Rel input, List<Named> keys, List<Agg> aggregates, String as) implements Rel {
        public GroupBy {
            nonNull(input);
            keys = List.copyOf(keys);
            aggregates = List.copyOf(aggregates);
            if (keys.isEmpty() && aggregates.isEmpty()) {
                throw new IllegalArgumentException("a grouping with no keys and no aggregates");
            }
            checkName("source", as);
        }
    }

    /** A sort key: ascending puts {@code null} first, as the value order does; descending reverses it. */
    record SortKey(Expr expr, boolean descending) {
        public SortKey {
            nonNull(expr);
        }
    }

    record Sort(Rel input, List<SortKey> keys) implements Rel {
        public Sort {
            nonNull(input);
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("a sort with no keys");
            }
        }
    }

    /** At most {@code count} rows of {@code input} after skipping {@code offset}. */
    record Limit(Rel input, long count, long offset) implements Rel {
        public Limit {
            nonNull(input);
            if (count < 0 || offset < 0) {
                throw new IllegalArgumentException("limit " + count + " offset " + offset);
            }
        }
    }

    /** References to load with the result: from {@code source}, the path of reference columns to follow. */
    record FetchPath(String source, List<String> references) {
        public FetchPath {
            checkName("source", source);
            references = List.copyOf(references);
            if (references.isEmpty()) {
                throw new IllegalArgumentException("a fetch of no reference");
            }
            references.forEach(r -> checkName("column", r));
        }
    }

    /** The rows of {@code input}, with the entities the paths reach loaded alongside (architecture.md §3.1). */
    record Fetch(Rel input, List<FetchPath> paths) implements Rel {
        public Fetch {
            nonNull(input);
            paths = List.copyOf(paths);
            if (paths.isEmpty()) {
                throw new IllegalArgumentException("a fetch of nothing");
            }
        }
    }

    /**
     * Which way a traversal follows edges: from source to target ({@code OUT}), from target to source ({@code IN}), or
     * both, out-edges then in-edges, an edge that is both (a self-loop) counted once (slice 3 plan §4).
     */
    enum Direction { OUT, IN, BOTH }

    /** The deepest a {@link Reach} may go (slice 3 plan §4). */
    int MAX_REACH = 64;

    /**
     * One hop (slice 3 plan §7.5): for each row of {@code input}, each edge with one of {@code labels} of
     * {@code graph} at its {@code source} entity in {@code direction}, binding the far node as {@code nodeAs} and, for
     * an edge table's label, the edge's row as {@code edgeAs}. A left hop keeps a row with no edge, binding nulls.
     *
     * @param edgeAs the edge's binding, or {@code null} to bind none; a reference label has no row to bind
     */
    record Expand(Rel input, String source, String graph, List<String> labels, Direction direction, String edgeAs,
                  String nodeAs, JoinKind kind) implements Rel {
        public Expand {
            nonNull(input, direction, kind);
            checkName("source", source);
            checkName("graph", graph);
            labels = checkLabels(labels);
            if (edgeAs != null) {
                checkName("source", edgeAs);
            }
            checkName("source", nodeAs);
            if (nodeAs.equals(edgeAs)) {
                throw new IllegalArgumentException("a hop binds its edge and its node as one name: " + nodeAs);
            }
        }
    }

    /**
     * Variable-length reach (slice 3 plan §7.6): for each row of {@code input}, breadth first from its {@code source}
     * entity along {@code labels} of {@code graph} in {@code direction}, each node once at its shortest depth; a row per
     * node first reached at a depth in {@code [min, max]}, binding it as {@code nodeAs} and its depth, an {@code int4},
     * as the one column {@code depth} of {@code depthAs}. Depth 0 is the start itself.
     *
     * @param depthAs the depth's binding, or {@code null} to bind none
     */
    record Reach(Rel input, String source, String graph, List<String> labels, Direction direction, int min, int max,
                 String nodeAs, String depthAs) implements Rel {
        public Reach {
            nonNull(input, direction);
            checkName("source", source);
            checkName("graph", graph);
            labels = checkLabels(labels);
            if (min < 0 || max < min || max > MAX_REACH) {
                throw new IllegalArgumentException("a reach from depth " + min + " to " + max + ": need 0 <= min <= "
                        + "max <= " + MAX_REACH);
            }
            checkName("source", nodeAs);
            if (depthAs != null) {
                checkName("source", depthAs);
            }
            if (nodeAs.equals(depthAs)) {
                throw new IllegalArgumentException("a reach binds its node and its depth as one name: " + nodeAs);
            }
        }
    }

    /**
     * The first row of {@code input} of each distinct tuple of {@code keys}, in input order; keys compare as
     * {@code =} does, except that nulls are equal (slice 3 plan §4).
     */
    record Distinct(Rel input, List<Expr> keys) implements Rel {
        public Distinct {
            nonNull(input);
            keys = List.copyOf(keys);
            if (keys.isEmpty()) {
                throw new IllegalArgumentException("a distinct with no keys");
            }
        }
    }

    /**
     * The {@code k} best rows of {@code input} by the score of {@code source}'s vector in {@code space} against
     * {@code query} in {@code mode} (slice 4 plan §6), best first, equal scores by entity ID, then as they came. A row
     * whose entity has no vector, or no score in the mode (a zero vector under {@code cosine}), is left out.
     *
     * @param space   a key ({@code doc@v1}), or a base name ({@code doc}) for its default version at the snapshot
     * @param k       at least 1; at most {@code query.maxRows} when it runs
     * @param scoreAs the score's binding, one {@code float8} column {@code score}, or {@code null} to bind none
     */
    record Nearest(Rel input, String source, String space, dev.vexelray.knowledge.api.vector.ScoreMode mode,
                   dev.vexelray.knowledge.api.vector.Vec query, long k, String scoreAs) implements Rel {
        public Nearest {
            nonNull(input, mode, query);
            checkName("source", source);
            checkSpace(space);
            if (k < 1) {
                throw new IllegalArgumentException("the nearest " + k + ": k is at least 1");
            }
            if (scoreAs != null) {
                checkName("source", scoreAs);
                if (scoreAs.equals(source)) {
                    throw new IllegalArgumentException("a nearest binds its score as its source's name: " + source);
                }
            }
        }
    }

    /**
     * Checks an embedding space's name: a base name, or a key {@code <base>@<version>}, the version lower-case
     * letters, digits and underscores.
     */
    static void checkSpace(String space) {
        if (space == null) {
            throw new IllegalArgumentException("bad embedding space name: null");
        }
        int at = space.indexOf('@');
        checkName("embedding space", at < 0 ? space : space.substring(0, at));
        if (at >= 0) {
            String version = space.substring(at + 1);
            if (version.isEmpty() || version.length() > 128 || !version.chars().allMatch(c -> c == '_'
                    || c >= 'a' && c <= 'z' || c >= '0' && c <= '9')) {
                throw new IllegalArgumentException("bad embedding space name: " + space);
            }
        }
    }

    /** A traversal's labels: at least one, distinct, each a name or {@code <table>.<column>}. */
    private static List<String> checkLabels(List<String> labels) {
        labels = List.copyOf(labels);
        if (labels.isEmpty()) {
            throw new IllegalArgumentException("a traversal along no label");
        }
        if (new java.util.HashSet<>(labels).size() != labels.size()) {
            throw new IllegalArgumentException("a traversal names a label twice: " + labels);
        }
        for (String l : labels) {
            int dot = l.indexOf('.');
            if (dot < 0) {
                checkName("label", l);
            } else {
                checkName("label", l.substring(0, dot));
                checkName("label", l.substring(dot + 1));
            }
        }
        return labels;
    }

    /**
     * Checks a name as the catalog does: an ASCII letter or underscore, then ASCII letters, digits and underscores, at
     * most 128 characters.
     */
    static void checkName(String what, String name) {
        boolean ok = name != null && !name.isEmpty() && name.length() <= 128;
        for (int i = 0; ok && i < name.length(); i++) {
            char c = name.charAt(i);
            ok = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || i > 0 && c >= '0' && c <= '9';
        }
        if (!ok) {
            throw new IllegalArgumentException("bad " + what + " name: " + name);
        }
    }

    static void nonNull(Object... parts) {
        for (Object p : parts) {
            if (p == null) {
                throw new IllegalArgumentException("a plan node with a missing part");
            }
        }
    }
}
