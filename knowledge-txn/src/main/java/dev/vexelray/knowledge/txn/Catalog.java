package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EdgeDef;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrCodec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.store.Changes;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The catalog (slice 1 plan §7.4): the schema as rows. Each table's definition is a row of {@code $table} keyed by
 * its catalog id, which is also its object id in the store and the classifier in its rows' entity IDs; the next id
 * is the one row of {@code $sequence}. DDL commits are ordinary writes to those rows, so a schema change is a
 * transaction like any other, and the schema at snapshot S is read like any data at S.
 *
 * <p>Graphs (slice 3 plan §7.3) are rows of {@code $graph}, keyed by name: a graph holds no data, so it has no
 * object id.
 *
 * <p>Embedding spaces (slice 4 plan §7.2) are rows of {@code $embedding}, keyed by key, holding the definition and
 * the state. A space's vectors are in its system tables ({@code $vec:<key>:<table>}), which are tables like any other
 * in {@code $table}: extensions of the entity tables the space applies to.
 *
 * <p>Slice 1 keeps a table's whole definition in its {@code $table} row, rather than splitting columns and indexes
 * into {@code $column} and {@code $index}: the definition is only ever read and written whole.
 */
public final class Catalog {

    /**
     * A table as the catalog holds it.
     *
     * @param indexIds the object id of each of {@link TableDef#allIndexes}: the declared indexes, then the reverse
     *                 indexes of its references
     * @param idIndexId the object id of its ID index (ID to storage key, slice 2 plan §7.6) if it is hierarchical,
     *                  else 0
     * @param building  the indexes and checks of its definition still being built (slice 2 plan §7.7): maintained and
     *                  enforced by every write, but an index is not read until it is public
     * @param owner     the role that created it (M6 plan A-4), which may change it and grant on it; {@code $owner}
     *                  for a table created in process, or stored before M6
     * @param rowSecurity whether its rows are filtered by its row policies (M6 plan A-6)
     */
    public record Table(int id, TableDef def, List<Integer> indexIds, int idIndexId, List<String> building,
                        String owner, boolean rowSecurity) {

        public Table {
            indexIds = List.copyOf(indexIds);
            building = List.copyOf(building);
            java.util.Objects.requireNonNull(owner, "owner");
            if (indexIds.size() != def.allIndexes().size()) {
                throw new IllegalArgumentException("one object id per index");
            }
            if ((idIndexId != 0) != def.hierarchical()) {
                throw new IllegalArgumentException("an ID index if and only if hierarchical");
            }
        }

        /** A table owned by {@code $owner}, without row security. */
        public Table(int id, TableDef def, List<Integer> indexIds, int idIndexId, List<String> building) {
            this(id, def, indexIds, idIndexId, building, Role.OWNER, false);
        }

        public Table(int id, TableDef def, List<Integer> indexIds, int idIndexId) {
            this(id, def, indexIds, idIndexId, List.of());
        }

        public Table(int id, TableDef def, List<Integer> indexIds) {
            this(id, def, indexIds, 0);
        }

        /**
         * This table with a new definition, index ids and builds: the same id, ID index, owner and row security. What a
         * schema change or a finished build writes.
         */
        public Table changed(TableDef newDef, List<Integer> newIndexIds, List<String> newBuilding) {
            return new Table(id, newDef, newIndexIds, idIndexId, newBuilding, owner, rowSecurity);
        }

        /** This table with row security on or off. */
        public Table withRowSecurity(boolean on) {
            return new Table(id, def, indexIds, idIndexId, building, owner, on);
        }

        /** Whether the index or check named {@code name} is still being built. */
        public boolean isBuilding(String name) {
            return building.contains(name);
        }

        /** The object id of the index named {@code index}, or -1. */
        public int indexId(String index) {
            List<IndexDef> all = def.allIndexes();
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).name().equals(index)) {
                    return indexIds.get(i);
                }
            }
            return -1;
        }

        /** Its row in {@code $table}: what a write to the table guards against concurrent schema changes. */
        public byte[] catalogKey() {
            return Catalog.tableKey(id);
        }
    }

    /** The schema at one moment: its tables, its graphs by name, and its embedding spaces by key. */
    public record Schema(Map<String, Table> byName, Map<Integer, Table> byId, Map<String, GraphDef> graphs,
                         Map<String, EmbeddingDef> embeddings) {

        /** A schema without graphs or spaces. */
        public Schema(Map<String, Table> byName, Map<Integer, Table> byId) {
            this(byName, byId, Map.of(), Map.of());
        }

        /** A schema without spaces. */
        public Schema(Map<String, Table> byName, Map<Integer, Table> byId, Map<String, GraphDef> graphs) {
            this(byName, byId, graphs, Map.of());
        }

        /** The space with key {@code key}, in its state at this moment. */
        public Optional<EmbeddingDef> embedding(String key) {
            return Optional.ofNullable(embeddings.get(key));
        }

        /** The keys of the spaces applying to the table {@code table}, sorted. */
        public List<String> embeddingsOn(String table) {
            return embeddings.values().stream().filter(e -> e.tables().contains(table)).map(EmbeddingDef::key)
                    .sorted().toList();
        }

        public Optional<Table> table(String name) {
            return Optional.ofNullable(byName.get(name));
        }

        public Optional<GraphDef> graph(String name) {
            return Optional.ofNullable(graphs.get(name));
        }

        /** The names of the graphs naming the table {@code table}, sorted. */
        public List<String> graphsNaming(String table) {
            return graphs.values().stream().filter(g -> g.names(table)).map(GraphDef::name).sorted().toList();
        }

        /**
         * The table holding the index named {@code index}, and the index's position in its
         * {@link TableDef#allIndexes}.
         */
        public Optional<Map.Entry<Table, Integer>> index(String index) {
            for (Table t : byName.values()) {
                List<IndexDef> all = t.def().allIndexes();
                for (int i = 0; i < all.size(); i++) {
                    if (all.get(i).name().equals(index)) {
                        return Optional.of(Map.entry(t, i));
                    }
                }
            }
            return Optional.empty();
        }

        /** The extension tables of the table named {@code base}, by id. */
        public List<Table> extensionsOf(String base) {
            List<Table> out = new ArrayList<>();
            for (Table t : byName.values()) {
                if (base.equals(t.def().extensionOf())) {
                    out.add(t);
                }
            }
            out.sort(java.util.Comparator.comparingInt(Table::id));
            return out;
        }

        /** Whether {@code descendant} is {@code ancestor} or below it, following parents. */
        public boolean descends(String descendant, String ancestor) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String t = descendant; t != null && seen.add(t); ) {
                if (t.equals(ancestor)) {
                    return true;
                }
                Table table = byName.get(t);
                t = table == null || !table.def().hierarchical() ? null : table.def().parentRef().target();
            }
            return false;
        }

        /** Every reference to the table named {@code target}: each referring table with its reference. */
        public List<Map.Entry<Table, RefDef>> referencesTo(String target) {
            List<Map.Entry<Table, RefDef>> out = new ArrayList<>();
            for (Table t : byName.values()) {
                for (RefDef r : t.def().references()) {
                    if (r.target().equals(target)) {
                        out.add(Map.entry(t, r));
                    }
                }
            }
            out.sort(java.util.Comparator.comparingInt((Map.Entry<Table, RefDef> e) -> e.getKey().id())
                    .thenComparing(e -> e.getValue().column()));
            return out;
        }
    }

    static final byte[] SEQUENCE_ROW = Keys.encode(List.of(ColumnType.INT4), List.of(0));
    /**
     * Format 2 adds each index's object id; format 3 references, their reverse indexes' ids, and checks as IR; format
     * 4 the parent, the extension's base and the ID index's object id; format 5 the indexes and checks being built;
     * format 6 an edge's source and target; format 7 (M6 plan §6.1) the owner and whether row security is on. A row of
     * an earlier format reads as owned by {@code $owner}, without row security.
     */
    private static final int FORMAT = 7;
    /** The format of a {@code $graph} row. */
    private static final int GRAPH_FORMAT = 1;
    /** The format of an {@code $embedding} row. */
    private static final int EMBEDDING_FORMAT = 2;

    private final VersionStore store;
    /** When the schema changed: what finds a decoded schema without reading its rows (slice 6 plan §6.11). */
    private final Changes changes;
    /** Decoded schemas by the change that made them, the latest used last. */
    private final Map<Timestamp, Schema> byChange = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Timestamp, Schema> e) {
            return size() > 32;
        }
    };

    Catalog(VersionStore store) throws IOException {
        this.store = store;
        this.changes = store.follow(SystemObjects.TABLE, SystemObjects.GRAPH, SystemObjects.EMBEDDING);
    }

    /**
     * Decoded schemas by their version: the commit timestamp of every visible $table row, in key order, then of every
     * visible $graph row, then of every visible $embedding row.
     */
    private final Map<List<List<Timestamp>>, Schema> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<List<Timestamp>>, Schema> e) {
            return size() > 32;
        }
    };

    /**
     * The schema at {@code at}. The caller has been served its three objects at {@code at}, or waited for the
     * watermark; or passes {@link Timestamp#MAX} for the schema as now applied.
     */
    public Schema at(Timestamp at) throws IOException {
        Timestamp change = changes.asOf(at);
        if (change == null) {
            return read(at);
        }
        synchronized (byChange) {
            Schema known = byChange.get(change);
            if (known != null) {
                return known;
            }
        }
        // Read at the change, not at `at`: the same rows, and never those of a commit still being applied.
        Schema s = read(change);
        synchronized (byChange) {
            byChange.put(change, s);
        }
        return s;
    }

    private Schema read(Timestamp at) throws IOException {
        List<byte[]> rows = new ArrayList<>();
        List<Timestamp> version = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.TABLE, new byte[0], null, at)) {
            while (c.next()) {
                rows.add(c.value());
                version.add(c.ts());
            }
        }
        List<byte[]> graphRows = new ArrayList<>();
        List<Timestamp> graphVersion = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.GRAPH, new byte[0], null, at)) {
            while (c.next()) {
                graphRows.add(c.value());
                graphVersion.add(c.ts());
            }
        }
        List<byte[]> embeddingRows = new ArrayList<>();
        List<Timestamp> embeddingVersion = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.EMBEDDING, new byte[0], null, at)) {
            while (c.next()) {
                embeddingRows.add(c.value());
                embeddingVersion.add(c.ts());
            }
        }
        List<List<Timestamp>> key = List.of(version, graphVersion, embeddingVersion);
        synchronized (cache) {
            Schema cached = cache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        Map<String, Table> byName = new HashMap<>();
        Map<Integer, Table> byId = new HashMap<>();
        for (byte[] row : rows) {
            Table t = decode(row);
            byName.put(t.def.name(), t);
            byId.put(t.id, t);
        }
        Map<String, GraphDef> graphs = new HashMap<>();
        for (byte[] row : graphRows) {
            GraphDef g = decodeGraph(row);
            graphs.put(g.name(), g);
        }
        Map<String, EmbeddingDef> embeddings = new HashMap<>();
        for (byte[] row : embeddingRows) {
            EmbeddingDef e = decodeEmbedding(row);
            embeddings.put(e.key(), e);
        }
        Schema s = new Schema(Map.copyOf(byName), Map.copyOf(byId), Map.copyOf(graphs), Map.copyOf(embeddings));
        synchronized (cache) {
            cache.put(key, s);
        }
        return s;
    }

    /** The next catalog id, as of {@code at}. The caller has waited for the applied watermark to reach {@code at}. */
    public int nextId(Timestamp at) throws IOException {
        byte[] row = store.get(SystemObjects.SEQUENCE, SEQUENCE_ROW, at);
        if (row == null) {
            return SystemObjects.FIRST_USER;
        }
        if (row.length != 4) {
            throw new StoreCorruptedException("the $sequence row is " + row.length + " bytes");
        }
        return (row[0] & 0xFF) << 24 | (row[1] & 0xFF) << 16 | (row[2] & 0xFF) << 8 | row[3] & 0xFF;
    }

    static byte[] sequenceValue(int next) {
        return new byte[] {(byte) (next >>> 24), (byte) (next >>> 16), (byte) (next >>> 8), (byte) next};
    }

    static byte[] tableKey(int id) {
        return Keys.encode(List.of(ColumnType.INT4), List.of(id));
    }

    /** A table's {@code $table} row. */
    static byte[] encode(Table t) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        Varint.write(out, t.id);
        TableDef d = t.def;
        text(out, d.name());
        Varint.write(out, d.columns().size());
        for (ColumnDef c : d.columns()) {
            text(out, c.name());
            out.writeByte(c.type().code());
            out.writeByte(c.notNull() ? 1 : 0);
        }
        Varint.write(out, d.indexes().size());
        for (IndexDef i : d.indexes()) {
            text(out, i.name());
            out.writeByte(i.unique() ? 1 : 0);
            Varint.write(out, i.columns().size());
            for (String c : i.columns()) {
                text(out, c);
            }
        }
        Varint.write(out, d.references().size());
        for (RefDef r : d.references()) {
            text(out, r.column());
            text(out, r.target());
            out.writeByte(r.onDelete().code());
        }
        Varint.write(out, d.checks().size());
        for (CheckDef k : d.checks()) {
            text(out, k.name());
            byte[] ir = IrCodec.encode(checkExpr(k));
            Varint.write(out, ir.length);
            out.writeBytes(ir);
        }
        text(out, d.parent() == null ? "" : d.parent());
        text(out, d.extensionOf() == null ? "" : d.extensionOf());
        text(out, d.isEdge() ? d.edge().source() : "");
        text(out, d.isEdge() ? d.edge().target() : "");
        for (int indexId : t.indexIds) {
            Varint.write(out, indexId);
        }
        if (d.hierarchical()) {
            Varint.write(out, t.idIndexId);
        }
        Varint.write(out, t.building.size());
        for (String b : t.building) {
            text(out, b);
        }
        text(out, t.owner);
        out.writeByte(t.rowSecurity ? 1 : 0);
        return out.toByteArray();
    }

    /**
     * A check's expression, parsed from its text form.
     *
     * @throws IllegalArgumentException if it does not parse
     */
    static Expr checkExpr(CheckDef k) {
        try {
            return IrText.parseExpr(k.expr());
        } catch (ExprException e) {
            throw new IllegalArgumentException("check " + k.name() + ": " + e.getMessage(), e);
        }
    }

    /** A check with its expression in canonical text form, as the catalog gives it back. */
    static CheckDef canonical(CheckDef k) {
        return new CheckDef(k.name(), IrText.print(checkExpr(k)));
    }

    static Table decode(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = new ByteReader(row);
            long format = Varint.read(in);
            if (format < 2 || format > FORMAT) {
                throw new StoreCorruptedException("a $table row has format " + format);
            }
            int id = Varint.readLength(in, Integer.MAX_VALUE);
            String name = text(in);
            List<ColumnDef> columns = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                columns.add(new ColumnDef(text(in), ColumnType.ofCode(in.readByte()), in.readByte() == 1));
            }
            List<IndexDef> indexes = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                String index = text(in);
                boolean unique = in.readByte() == 1;
                List<String> cols = new ArrayList<>();
                for (int k = Varint.readLength(in, in.remaining()); k > 0; k--) {
                    cols.add(text(in));
                }
                indexes.add(new IndexDef(index, cols, unique));
            }
            List<RefDef> references = new ArrayList<>();
            List<CheckDef> checks = new ArrayList<>();
            if (format >= 3) {
                for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                    references.add(new RefDef(text(in), text(in), DeleteRule.ofCode(in.readByte())));
                }
                for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                    String check = text(in);
                    Expr expr = IrCodec.decodeExpr(in.readBytes(Varint.readLength(in, in.remaining())));
                    checks.add(new CheckDef(check, IrText.print(expr)));
                }
            }
            String parent = null;
            String extensionOf = null;
            if (format >= 4) {
                parent = text(in);
                extensionOf = text(in);
                parent = parent.isEmpty() ? null : parent;
                extensionOf = extensionOf.isEmpty() ? null : extensionOf;
            }
            EdgeDef edge = null;
            if (format >= 6) {
                String source = text(in);
                String target = text(in);
                edge = source.isEmpty() ? null : new EdgeDef(source, target);
            }
            TableDef def = new TableDef(name, columns, indexes, references, checks, parent, extensionOf, edge);
            List<Integer> indexIds = new ArrayList<>();
            for (int k = 0; k < def.allIndexes().size(); k++) {
                indexIds.add(Varint.readLength(in, Integer.MAX_VALUE));
            }
            int idIndexId = def.hierarchical() ? Varint.readLength(in, Integer.MAX_VALUE) : 0;
            List<String> building = new ArrayList<>();
            if (format >= 5) {
                for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                    building.add(text(in));
                }
            }
            String owner = Role.OWNER;
            boolean rowSecurity = false;
            if (format >= 7) {
                owner = text(in);
                rowSecurity = in.readByte() == 1;
            }
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after a $table row");
            }
            return new Table(id, def, indexIds, idIndexId, building, owner, rowSecurity);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $table row: " + e.getMessage());
        }
    }

    /** A graph's key in {@code $graph}: its name. */
    static byte[] graphKey(String name) {
        return Keys.encode(List.of(ColumnType.TEXT), List.of(name));
    }

    /** A graph's {@code $graph} row, format 1: its name, its nodes, and each label's name, table and column. */
    static byte[] encodeGraph(GraphDef g) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, GRAPH_FORMAT);
        text(out, g.name());
        Varint.write(out, g.nodes().size());
        for (String n : g.nodes()) {
            text(out, n);
        }
        Varint.write(out, g.labels().size());
        for (GraphDef.Label l : g.labels()) {
            text(out, l.name());
            text(out, l.table());
            text(out, l.column() == null ? "" : l.column());
        }
        return out.toByteArray();
    }

    static GraphDef decodeGraph(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = new ByteReader(row);
            long format = Varint.read(in);
            if (format != GRAPH_FORMAT) {
                throw new StoreCorruptedException("a $graph row has format " + format);
            }
            String name = text(in);
            List<String> nodes = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                nodes.add(text(in));
            }
            List<GraphDef.Label> labels = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                String label = text(in);
                String table = text(in);
                String column = text(in);
                labels.add(new GraphDef.Label(label, table, column.isEmpty() ? null : column));
            }
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after a $graph row");
            }
            return new GraphDef(name, nodes, labels);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $graph row: " + e.getMessage());
        }
    }

    /** A space's key in {@code $embedding}: its key. */
    static byte[] embeddingKey(String key) {
        return Keys.encode(List.of(ColumnType.TEXT), List.of(key));
    }

    /**
     * A space's {@code $embedding} row, format 2: its key; its tables and sources; its element type's code and its
     * dimensions; whether it is synchronous; each vector index's kind, metric (by name) and parameters (count, then each
     * name and value, sorted); whether it has a threshold, and the threshold's bits; its state (by name). Format 1,
     * slice 4's first, had only HNSW indexes, each its metric, m and efConstruction; it is still read.
     */
    static byte[] encodeEmbedding(EmbeddingDef e) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, EMBEDDING_FORMAT);
        text(out, e.key());
        Varint.write(out, e.tables().size());
        e.tables().forEach(t -> text(out, t));
        Varint.write(out, e.sources().size());
        e.sources().forEach(s -> text(out, s));
        Varint.write(out, e.type().code());
        Varint.write(out, e.dims());
        Varint.write(out, e.synchronous() ? 1 : 0);
        Varint.write(out, e.indexes().size());
        for (EmbeddingDef.VectorIndex v : e.indexes()) {
            text(out, v.kind());
            text(out, v.metric().name());
            Varint.write(out, v.params().size());
            for (Map.Entry<String, String> p : v.params().entrySet()) {
                text(out, p.getKey());
                text(out, p.getValue());
            }
        }
        Varint.write(out, e.threshold() == null ? 0 : 1);
        if (e.threshold() != null) {
            long bits = Double.doubleToRawLongBits(e.threshold());
            for (int i = 0; i < 8; i++) {
                out.writeBytes(new byte[] {(byte) (bits >>> (8 * i))});
            }
        }
        text(out, e.state().name());
        return out.toByteArray();
    }

    static EmbeddingDef decodeEmbedding(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = new ByteReader(row);
            long format = Varint.read(in);
            if (format != EMBEDDING_FORMAT && format != 1) {
                throw new StoreCorruptedException("an $embedding row has format " + format);
            }
            String key = text(in);
            List<String> tables = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                tables.add(text(in));
            }
            List<String> sources = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                sources.add(text(in));
            }
            ElementType type = ElementType.ofCode((int) Varint.read(in));
            int dims = (int) Varint.read(in);
            boolean synchronous = Varint.read(in) != 0;
            List<EmbeddingDef.VectorIndex> indexes = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                if (format == 1) {
                    ScoreMode metric = ScoreMode.valueOf(text(in));
                    indexes.add(EmbeddingDef.Hnsw.of(metric, (int) Varint.read(in), (int) Varint.read(in)));
                    continue;
                }
                String kind = text(in);
                ScoreMode metric = ScoreMode.valueOf(text(in));
                Map<String, String> params = new java.util.TreeMap<>();
                for (int p = Varint.readLength(in, in.remaining()); p > 0; p--) {
                    String name = text(in);
                    if (params.put(name, text(in)) != null) {
                        throw new StoreCorruptedException("an $embedding row names parameter " + name + " twice");
                    }
                }
                indexes.add(new EmbeddingDef.VectorIndex(kind, metric, params));
            }
            Double threshold = null;
            if (Varint.read(in) != 0) {
                byte[] b = in.readBytes(8);
                long bits = 0;
                for (int i = 0; i < 8; i++) {
                    bits |= (b[i] & 0xFFL) << (8 * i);
                }
                threshold = Double.longBitsToDouble(bits);
            }
            EmbeddingState state = EmbeddingState.valueOf(text(in));
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after an $embedding row");
            }
            return new EmbeddingDef(key, tables, sources, type, dims, synchronous, indexes, threshold, state);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("an $embedding row: " + e.getMessage());
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }
}
