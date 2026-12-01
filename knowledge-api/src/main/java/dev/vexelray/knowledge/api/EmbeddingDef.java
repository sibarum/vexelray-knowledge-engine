package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * An embedding space: one version of a semantic index (architecture.md §5.5, slice 4 plan §7.1, §7.2). Its vectors
 * are stored per entity table in a system table, {@link #storage(String)}, an extension of the entity table, so an
 * entity holds at most one vector per space and loses it with itself.
 *
 * @param key         {@code <base>@<version>}, unique among spaces: {@code doc@v1}. The base is a name; the version
 *                    lower-case letters, digits and underscores. A query naming only the base gets its default version
 * @param tables      the entity tables it applies to, at least one, distinct
 * @param sources     the columns its vectors are computed from, in every one of {@code tables}, distinct; a change to
 *                    one makes an entity's vector stale (with the vector's instruction)
 * @param type        the element type
 * @param dims        the number of dimensions, 1 to {@link Vec#MAX_DIMENSIONS}
 * @param synchronous whether a commit that inserts an entity, or changes a source, must also write its vector
 * @param indexes     its vector indexes, at most one per metric; flat search needs none
 * @param threshold   its entity-resolution threshold (architecture.md §5.4), or {@code null}
 * @param state       its state: as declared, or as the catalog holds it now
 */
public record EmbeddingDef(String key, List<String> tables, List<String> sources, ElementType type, int dims,
                           boolean synchronous, List<VectorIndex> indexes, Double threshold, EmbeddingState state) {

    /** The prefix of every space's vector tables. */
    public static final String STORAGE_PREFIX = "$vec:";

    /**
     * A vector index of a space, for one metric (architecture.md §10, §17 Q25): an index plugin's kind and its
     * parameters, which the plugin checks when the space is registered or created. A plugin is registered with the
     * shard in code; a kind no plugin has is refused.
     *
     * @param kind   the plugin's kind: {@code hnsw}, or one registered beside it
     * @param metric the scoring mode the index is built for; a search in another mode over-fetches and re-scores
     * @param params the plugin's parameters, by name, kept sorted so the definition has one form
     */
    public record VectorIndex(String kind, ScoreMode metric, java.util.Map<String, String> params) {

        public VectorIndex {
            Names.check("vector index kind", kind);
            if (metric == null) {
                throw new IllegalArgumentException("vector index " + kind + " needs a metric");
            }
            java.util.TreeMap<String, String> sorted = new java.util.TreeMap<>();
            for (java.util.Map.Entry<String, String> e : params.entrySet()) {
                Names.check("vector index parameter", e.getKey());
                if (e.getValue() == null) {
                    throw new IllegalArgumentException("vector index " + kind + ": parameter " + e.getKey()
                            + " has no value");
                }
                sorted.put(e.getKey(), e.getValue());
            }
            params = java.util.Collections.unmodifiableMap(sorted);
        }

        /** The integer parameter {@code name}, or {@code otherwise} if it is not given. */
        public int intParam(String name, int otherwise) {
            String v = params.get(name);
            if (v == null) {
                return otherwise;
            }
            try {
                return Integer.parseInt(v);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("vector index " + kind + ": parameter " + name + " is not an "
                        + "integer: " + v);
            }
        }
    }

    /** How many a search in a mode other than an index's metric fetches, per row wanted, to re-score (slice 4 §4). */
    public static final int OVER_FETCH = 4;

    /**
     * HNSW, the first vector index plugin's kind (slice 4 plan §4): its parameters {@code m} (neighbours per node
     * above layer 0, twice that at layer 0; 2 to 128) and {@code ef_construction} (the candidate list while building;
     * {@code m} to 4,096), and its search beam.
     */
    public static final class Hnsw {

        public static final String KIND = "hnsw";
        public static final int DEFAULT_M = 16;
        public static final int DEFAULT_EF_CONSTRUCTION = 200;
        /**
         * The least search beam (slice 4 plan §4, architecture.md §17 Q24, provisional): a search for k holds
         * max(2k, this). 128 keeps recall@10 at 0.95 for every metric on embedding-like data.
         */
        public static final int EF_FLOOR = 128;

        private Hnsw() {
        }

        /** The search beam for {@code want} rows: max(2·want, {@link #EF_FLOOR}), at most {@code Integer.MAX_VALUE}. */
        public static int ef(long want) {
            return (int) Math.min(Integer.MAX_VALUE, Math.max(2 * want, EF_FLOOR));
        }

        /** An HNSW index for {@code metric} with the default parameters. */
        public static VectorIndex of(ScoreMode metric) {
            return of(metric, DEFAULT_M, DEFAULT_EF_CONSTRUCTION);
        }

        /**
         * An HNSW index for {@code metric}.
         *
         * @throws IllegalArgumentException if a parameter is out of range
         */
        public static VectorIndex of(ScoreMode metric, int m, int efConstruction) {
            VectorIndex v = new VectorIndex(KIND, metric, java.util.Map.of("m", Integer.toString(m),
                    "ef_construction", Integer.toString(efConstruction)));
            List<String> problems = problems(v);
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException(String.join("; ", problems));
            }
            return v;
        }

        /** {@code v}'s {@code m}. */
        public static int m(VectorIndex v) {
            return v.intParam("m", DEFAULT_M);
        }

        /** {@code v}'s {@code ef_construction}. */
        public static int efConstruction(VectorIndex v) {
            return v.intParam("ef_construction", DEFAULT_EF_CONSTRUCTION);
        }

        /** What is wrong with an HNSW index's parameters; empty if nothing. */
        public static List<String> problems(VectorIndex v) {
            List<String> out = new java.util.ArrayList<>();
            for (String p : v.params().keySet()) {
                if (!p.equals("m") && !p.equals("ef_construction")) {
                    out.add("HNSW has no parameter " + p);
                }
            }
            try {
                int m = m(v);
                int ef = efConstruction(v);
                if (m < 2 || m > 128) {
                    out.add("HNSW m is 2 to 128, not " + m);
                }
                if (ef < m || ef > 4096) {
                    out.add("HNSW ef_construction is m to 4096, not " + ef);
                }
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
            return out;
        }
    }

    public EmbeddingDef {
        int at = key == null ? -1 : key.indexOf('@');
        if (at < 0 || at != key.lastIndexOf('@')) {
            throw new IllegalArgumentException("an embedding key is <base>@<version>, not " + key);
        }
        Names.check("embedding base", key.substring(0, at));
        String version = key.substring(at + 1);
        if (version.isEmpty() || version.length() > Names.MAX_LENGTH || !version.chars().allMatch(c -> c == '_'
                || c >= 'a' && c <= 'z' || c >= '0' && c <= '9')) {
            throw new IllegalArgumentException("an embedding version is lower-case letters, digits and underscores, not "
                    + version);
        }
        tables = List.copyOf(tables);
        sources = List.copyOf(sources);
        indexes = List.copyOf(indexes);
        if (tables.isEmpty()) {
            throw new IllegalArgumentException("embedding " + key + " applies to no table");
        }
        distinct(key, "table", tables);
        distinct(key, "source", sources);
        tables.forEach(t -> Names.check("table", t));
        sources.forEach(s -> Names.check("column", s));
        if (type == null || state == null) {
            throw new IllegalArgumentException("embedding " + key + " needs an element type and a state");
        }
        if (dims < 1 || dims > Vec.MAX_DIMENSIONS) {
            throw new IllegalArgumentException("embedding " + key + " has 1 to " + Vec.MAX_DIMENSIONS
                    + " dimensions, not " + dims);
        }
        Set<ScoreMode> metrics = new HashSet<>();
        for (VectorIndex h : indexes) {
            if (!metrics.add(h.metric())) {
                throw new IllegalArgumentException("embedding " + key + " has two vector indexes for " + h.metric());
            }
        }
        if (threshold != null && !Double.isFinite(threshold)) {
            throw new IllegalArgumentException("embedding " + key + "'s threshold is not finite: " + threshold);
        }
    }

    private static void distinct(String key, String what, List<String> names) {
        if (new HashSet<>(names).size() != names.size()) {
            throw new IllegalArgumentException("embedding " + key + " names a " + what + " twice: " + names);
        }
    }

    /** The base name: {@code doc} for {@code doc@v1}. */
    public String base() {
        return key.substring(0, key.indexOf('@'));
    }

    /** The name of the system table holding this space's vectors of {@code table}'s entities. */
    public String storage(String table) {
        return STORAGE_PREFIX + key + ":" + table;
    }

    /**
     * The key of the space a vector table belongs to, {@code doc@v1} for {@code $vec:doc@v1:chunk}; {@code null} if
     * {@code table} is not a vector table's name. A key holds no {@code :}, so the split is unambiguous.
     */
    public static String keyOfStorage(String table) {
        if (!table.startsWith(STORAGE_PREFIX)) {
            return null;
        }
        int colon = table.indexOf(':', STORAGE_PREFIX.length());
        return colon < 0 ? null : table.substring(STORAGE_PREFIX.length(), colon);
    }

    /** Whether a commit must write this space's vectors: synchronous, and {@code ACTIVE} or {@code DEFAULT}. */
    public boolean enforced() {
        return synchronous && (state == EmbeddingState.ACTIVE || state == EmbeddingState.DEFAULT);
    }

    /** The same space in {@code state}. */
    public EmbeddingDef withState(EmbeddingState state) {
        return new EmbeddingDef(key, tables, sources, type, dims, synchronous, indexes, threshold, state);
    }

    /**
     * The system table holding this space's vectors of {@code table}: an extension of it, with the encoded vector
     * ({@code vec}), its coefficient ({@code coef}, a {@code float32} value), its instruction and its source digest.
     */
    public TableDef storageTable(String table) {
        return TableDef.builder(storage(table))
                .column("vec", ColumnType.BYTES).notNull()
                .column("coef", ColumnType.FLOAT8).notNull()
                .column("instruction", ColumnType.TEXT)
                .column("digest", ColumnType.INT8).notNull()
                .extensionOf(table)
                .build();
    }
}
