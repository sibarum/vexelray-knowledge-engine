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
