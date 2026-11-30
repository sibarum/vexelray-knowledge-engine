package dev.vexelray.knowledge.api;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A table: its columns, in order, and its secondary indexes. Every row also has an entity ID ({@link Id}), which is
 * not a column: it is the row's identity and its storage key.
 *
 * <pre>{@code
 * TableDef person = TableDef.builder("person")
 *         .column("name", ColumnType.TEXT).notNull()
 *         .column("email", ColumnType.TEXT)
 *         .uniqueIndex("person_email", "email")
 *         .build();
 * }</pre>
 *
 * @param name    the table's name, unique in the database
 * @param columns its columns in order; at least one, names unique
 * @param indexes its secondary indexes; each names only its table's columns
 */
public record TableDef(String name, List<ColumnDef> columns, List<IndexDef> indexes) {

    public TableDef {
        Names.check("table", name);
        columns = List.copyOf(columns);
        indexes = List.copyOf(indexes);
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("table " + name + " has no columns");
        }
        Set<String> seen = new HashSet<>();
        for (ColumnDef c : columns) {
            if (!seen.add(c.name())) {
                throw new IllegalArgumentException("table " + name + " has two columns named " + c.name());
            }
        }
        Set<String> indexNames = new HashSet<>();
        for (IndexDef i : indexes) {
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

    /** The columns' types, in order: what the row codec needs. */
    public List<ColumnType> types() {
        return columns.stream().map(ColumnDef::type).toList();
    }

    /**
     * Checks that {@code row} may be stored in this table: one value per column, each of its column's type, and no
     * {@code null} in a {@code NOT NULL} column.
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
        return new TableDef(name, more, indexes);
    }

    /** Builds a {@link TableDef}. */
    public static final class Builder {

        private final String name;
        private final List<ColumnDef> columns = new ArrayList<>();
        private final List<IndexDef> indexes = new ArrayList<>();

        private Builder(String name) {
            Names.check("table", name);
            this.name = name;
        }

        /** Adds a nullable column. */
        public Builder column(String column, ColumnType type) {
            columns.add(new ColumnDef(column, type, false));
            return this;
        }

        /** Makes the column added last {@code NOT NULL}. */
        public Builder notNull() {
            if (columns.isEmpty()) {
                throw new IllegalStateException("notNull() before any column");
            }
            ColumnDef last = columns.removeLast();
            columns.add(new ColumnDef(last.name(), last.type(), true));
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

        public TableDef build() {
            return new TableDef(name, columns, indexes);
        }
    }
}
