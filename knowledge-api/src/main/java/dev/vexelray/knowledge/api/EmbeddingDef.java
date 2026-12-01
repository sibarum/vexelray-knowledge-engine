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
 * @param indexes     its HNSW indexes, at most one per metric; flat search needs none
 * @param threshold   its entity-resolution threshold (architecture.md §5.4), or {@code null}
 * @param state       its state: as declared, or as the catalog holds it now
 */
public record EmbeddingDef(String key, List<String> tables, List<String> sources, ElementType type, int dims,
                           boolean synchronous, List<Hnsw> indexes, Double threshold, EmbeddingState state) {

    /** The prefix of every space's vector tables. */
    public static final String STORAGE_PREFIX = "$vec:";

    /**
     * An HNSW index of a space, for one metric (architecture.md §5.3, slice 4 plan §4).
     *
     * @param metric         the scoring mode it is built for
     * @param m              neighbours per node above layer 0 (twice that at layer 0), 2 to 128
     * @param efConstruction the candidate list while building, at least {@code m}, at most 4,096
     */
    public record Hnsw(ScoreMode metric, int m, int efConstruction) {

        public static final int DEFAULT_M = 16;
        public static final int DEFAULT_EF_CONSTRUCTION = 200;

        public Hnsw {
            if (metric == null) {
                throw new IllegalArgumentException("an HNSW index needs a metric");
            }
            if (m < 2 || m > 128) {
                throw new IllegalArgumentException("HNSW m is 2 to 128, not " + m);
            }
            if (efConstruction < m || efConstruction > 4096) {
                throw new IllegalArgumentException("HNSW efConstruction is m to 4096, not " + efConstruction);
            }
        }

        /** An index for {@code metric} with the default parameters. */
        public static Hnsw of(ScoreMode metric) {
            return new Hnsw(metric, DEFAULT_M, DEFAULT_EF_CONSTRUCTION);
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
        for (Hnsw h : indexes) {
            if (!metrics.add(h.metric())) {
                throw new IllegalArgumentException("embedding " + key + " has two HNSW indexes for " + h.metric());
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
