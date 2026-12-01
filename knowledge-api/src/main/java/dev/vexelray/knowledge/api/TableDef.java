package dev.vexelray.knowledge.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A table: its columns, in order, its secondary indexes, its references and its check constraints. Every row also
 * has an entity ID ({@link Id}), which is not a column: it is the row's identity and its storage key.
 *
 * <pre>{@code
 * TableDef person = TableDef.builder("person")
 *         .column("name", ColumnType.TEXT).notNull()
 *         .column("email", ColumnType.TEXT)
 *         .column("age", ColumnType.INT4)
 *         .column("team", ColumnType.ID).references("team", DeleteRule.SET_NULL)
 *         .uniqueIndex("person_email", "email")
 *         .check("adult", "(>= age 18)")
 *         .build();
 * }</pre>
 *
 * <p>Each reference gets a reverse index ({@link #reverseIndex}), named {@code <table>__<column>}, which the engine
 * maintains like any other: {@link #allIndexes} lists the declared indexes, then the reverse ones.
 *
 * @param name       the table's name, unique in the database
 * @param columns    its columns in order; at least one, names unique
 * @param indexes    its declared secondary indexes; each names only its table's columns
 * @param references its references, at most one per column, each on an {@code id} column
 * @param checks      its check constraints, names unique
 * @param parent      the reference column naming each row's parent, making the table hierarchical (slice 2 plan
 *                    §7.6), or {@code null}: a {@code NOT NULL} reference, whose target is not the table itself
 * @param extensionOf the base table, if this is an extension table (slice 2 plan §7.6), or {@code null}: its rows
 *                    are keyed by their base entity, and it has no parent
 * @param edge        the source and target references, if this is an edge type (slice 3 plan §7.1), or {@code null}:
 *                    each a {@code NOT NULL} reference; not for an extension
 */
public record TableDef(String name, List<ColumnDef> columns, List<IndexDef> indexes, List<RefDef> references,
                       List<CheckDef> checks, String parent, String extensionOf, EdgeDef edge) {

    public TableDef {
        Names.checkTable(name);
        columns = List.copyOf(columns);
        indexes = List.copyOf(indexes);
        references = List.copyOf(references);
        checks = List.copyOf(checks);
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("table " + name + " has no columns");
        }
        Set<String> seen = new HashSet<>();
        for (ColumnDef c : columns) {
            if (!seen.add(c.name())) {
                throw new IllegalArgumentException("table " + name + " has two columns named " + c.name());
            }
        }
        Set<String> referring = new HashSet<>();
        for (RefDef r : references) {
            ColumnDef c = columns.stream().filter(d -> d.name().equals(r.column())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "reference " + r.column() + " names no column of " + name));
            if (c.type() != ColumnType.ID) {
                throw new IllegalArgumentException("reference " + name + "." + r.column() + " is of type "
                        + c.type() + ", not id");
            }
            if (!referring.add(r.column())) {
                throw new IllegalArgumentException("column " + name + "." + r.column() + " has two references");
            }
            if (r.onDelete() == DeleteRule.SET_NULL && c.notNull()) {
                throw new IllegalArgumentException("reference " + name + "." + r.column()
                        + " is SET_NULL on delete but NOT NULL");
            }
        }
        Set<String> indexNames = new HashSet<>();
        List<IndexDef> all = new ArrayList<>(indexes);
        for (RefDef r : references) {
            all.add(reverseIndexOf(name, r));
        }
        for (IndexDef i : all) {
            if (!indexNames.add(i.name())) {
                throw new IllegalArgumentException("table " + name + " has two indexes named " + i.name());
            }
            for (String c : i.columns()) {
                if (!seen.contains(c)) {
                    throw new IllegalArgumentException("index " + i.name() + " names no column of " + name + ": " + c);
                }
                if (columns.stream().anyMatch(d -> d.name().equals(c) && !d.type().isOrdered())) {
                    throw new IllegalArgumentException("index " + i.name() + " is over " + c + ", which has no order");
                }
            }
        }
        Set<String> checkNames = new HashSet<>();
        for (CheckDef k : checks) {
            if (!checkNames.add(k.name())) {
                throw new IllegalArgumentException("table " + name + " has two checks named " + k.name());
            }
        }
        if (parent != null) {
            String p = parent;
            RefDef r = references.stream().filter(x -> x.column().equals(p)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("parent " + p + " of " + name + " is not a reference"));
            if (!columns.get(columnIndexIn(columns, p)).notNull()) {
                throw new IllegalArgumentException("parent " + name + "." + p + " may not be null");
            }
            if (r.target().equals(name)) {
                throw new IllegalArgumentException("table " + name + " may not be its own parent");
            }
        }
        if (extensionOf != null) {
            Names.check("table", extensionOf);
            if (extensionOf.equals(name) || parent != null) {
                throw new IllegalArgumentException("extension " + name + " of " + extensionOf
                        + " may not extend itself or have a parent");
            }
        }
        if (edge != null) {
            if (extensionOf != null) {
                throw new IllegalArgumentException("extension " + name + " may not be an edge");
            }
            for (String end : List.of(edge.source(), edge.target())) {
                if (references.stream().noneMatch(x -> x.column().equals(end))) {
                    throw new IllegalArgumentException("edge end " + name + "." + end + " is not a reference");
                }
                if (!columns.get(columnIndexIn(columns, end)).notNull()) {
                    throw new IllegalArgumentException("edge end " + name + "." + end + " may not be null");
                }
            }
        }
    }

    /** A table that is not an edge type. */
    public TableDef(String name, List<ColumnDef> columns, List<IndexDef> indexes, List<RefDef> references,
                    List<CheckDef> checks, String parent, String extensionOf) {
        this(name, columns, indexes, references, checks, parent, extensionOf, null);
    }

    /** A table that is neither in a hierarchy nor an extension. */
    public TableDef(String name, List<ColumnDef> columns, List<IndexDef> indexes, List<RefDef> references,
                    List<CheckDef> checks) {
        this(name, columns, indexes, references, checks, null, null);
    }

    /** A table with no references or checks, as slice 1 has them. */
    public TableDef(String name, List<ColumnDef> columns, List<IndexDef> indexes) {
        this(name, columns, indexes, List.of(), List.of());
    }

    private static int columnIndexIn(List<ColumnDef> columns, String column) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(column)) {
                return i;
            }
        }
        return -1;
    }

    /** Whether rows are keyed by their parent's key, then their own ID. */
    public boolean hierarchical() {
        return parent != null;
    }

    /** Whether this is a system table, made by the engine (its name begins with {@code $}): no user may change it. */
    public boolean isSystem() {
        return name.startsWith("$");
    }

    /** Whether rows are edges, with a source and a target. */
    public boolean isEdge() {
        return edge != null;
    }

    /**
     * Whether rows are edges keyed under their source, so a node's out-edges of this type are one range under it
     * (architecture.md §4.3).
     */
    public boolean coLocated() {
        return edge != null && edge.source().equals(parent);
    }

    /** The parent reference, if the table is hierarchical. */
    public RefDef parentRef() {
        return references.stream().filter(r -> r.column().equals(parent)).findFirst().orElse(null);
    }

    /** A table definition built column by column. */
    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** The position of the column named {@code column}. */
    public int columnIndex(String column) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(column)) {
                return i;
            }
        }
        throw new IllegalArgumentException("table " + name + " has no column " + column);
    }

    /** Whether it has a column named {@code column}. */
    public boolean hasColumn(String column) {
        return columns.stream().anyMatch(c -> c.name().equals(column));
    }

    /** The columns' types, in order: what the row codec needs. */
    public List<ColumnType> types() {
        return columns.stream().map(ColumnDef::type).toList();
    }

    /** The reverse index of reference {@code r}: non-unique, on its column, named {@code <table>__<column>}. */
    public IndexDef reverseIndex(RefDef r) {
        return reverseIndexOf(name, r);
    }

    private static IndexDef reverseIndexOf(String table, RefDef r) {
        return new IndexDef(table + "__" + r.column(), List.of(r.column()), false);
    }

    /** Every index the engine maintains for the table: the declared ones, then one reverse index per reference. */
    public List<IndexDef> allIndexes() {
        List<IndexDef> all = new ArrayList<>(indexes);
        for (RefDef r : references) {
            all.add(reverseIndex(r));
        }
        return List.copyOf(all);
    }

    /**
     * Checks that {@code row} may be stored in this table: one value per column, each of its column's type, and no
     * {@code null} in a {@code NOT NULL} column. References and checks are the engine's, at commit.
     *
     * @return {@code row}
     * @throws IllegalArgumentException if it may not
     */
    public Row check(Row row) {
        if (row.size() != columns.size()) {
            throw new IllegalArgumentException(
                    "table " + name + " has " + columns.size() + " columns, the row " + row.size());
        }
        for (int i = 0; i < columns.size(); i++) {
            columns.get(i).check(row.get(i));
        }
        return row;
    }

    /**
     * The same table with a nullable column added at the end, the one change to columns slice 1 allows. Rows stored
     * before it read the new column as {@code null}.
     */
    public TableDef withColumn(String column, ColumnType type) {
        List<ColumnDef> more = new ArrayList<>(columns);
        more.add(new ColumnDef(column, type, false));
        return new TableDef(name, more, indexes, references, checks, parent, extensionOf, edge);
    }

    /** The same table with {@code index} added to its declared indexes. */
    public TableDef withIndex(IndexDef index) {
        List<IndexDef> more = new ArrayList<>(indexes);
        more.add(index);
        return new TableDef(name, columns, more, references, checks, parent, extensionOf, edge);
    }

    /** The same table with {@code check} added. */
    public TableDef withCheck(CheckDef check) {
        List<CheckDef> more = new ArrayList<>(checks);
        more.add(check);
        return new TableDef(name, columns, indexes, references, more, parent, extensionOf, edge);
    }

    /** The same table without the declared index or check named {@code name}. */
    public TableDef without(String name) {
        return new TableDef(this.name, columns, indexes.stream().filter(i -> !i.name().equals(name)).toList(),
                references, checks.stream().filter(k -> !k.name().equals(name)).toList(), parent, extensionOf, edge);
    }

    /** Builds a {@link TableDef}. */
    public static final class Builder {

        private final String name;
        private final List<ColumnDef> columns = new ArrayList<>();
        private final List<IndexDef> indexes = new ArrayList<>();
        private final List<RefDef> references = new ArrayList<>();
        private final List<CheckDef> checks = new ArrayList<>();
        private String parent;
        private String extensionOf;
        private String source;
        private String target;

        private Builder(String name) {
            Names.checkTable(name);
            this.name = name;
        }

        /** Adds a nullable column. */
        public Builder column(String column, ColumnType type) {
            columns.add(new ColumnDef(column, type, false));
            return this;
        }

        /** Makes the column added last {@code NOT NULL}. */
        public Builder notNull() {
            ColumnDef last = last("notNull()");
            columns.removeLast();
            columns.add(new ColumnDef(last.name(), last.type(), true));
            return this;
        }

        /** Makes the column added last, an {@code id} column, a reference to {@code target}. */
        public Builder references(String target, DeleteRule onDelete) {
            references.add(new RefDef(last("references()").name(), target, onDelete));
            return this;
        }

        private ColumnDef last(String what) {
            if (columns.isEmpty()) {
                throw new IllegalStateException(what + " before any column");
            }
            return columns.getLast();
        }

        /** Makes the column added last, a reference, the row's parent: the table becomes hierarchical. */
        public Builder parent() {
            parent = last("parent()").name();
            return this;
        }

        /** Makes the column added last, a {@code NOT NULL} reference, each row's source: the table is an edge type. */
        public Builder source() {
            source = last("source()").name();
            return this;
        }

        /** Makes the column added last, a {@code NOT NULL} reference, each row's target: the table is an edge type. */
        public Builder target() {
            target = last("target()").name();
            return this;
        }

        /** Makes the table an extension of {@code base}: one row per promoted base entity, keyed by it. */
        public Builder extensionOf(String base) {
            extensionOf = base;
            return this;
        }

        /** Adds a unique index over {@code columns}. */
        public Builder uniqueIndex(String index, String... columns) {
            indexes.add(new IndexDef(index, List.of(columns), true));
            return this;
        }

        /** Adds a non-unique index over {@code columns}. */
        public Builder index(String index, String... columns) {
            indexes.add(new IndexDef(index, List.of(columns), false));
            return this;
        }

        /** Adds a check constraint, an expression in the IR's text form. */
        public Builder check(String check, String expr) {
            checks.add(new CheckDef(check, expr));
            return this;
        }

        public TableDef build() {
            if ((source == null) != (target == null)) {
                throw new IllegalStateException("an edge type needs both source() and target()");
            }
            return new TableDef(name, columns, indexes, references, checks, parent, extensionOf,
                    source == null ? null : new EdgeDef(source, target));
        }
    }
}
