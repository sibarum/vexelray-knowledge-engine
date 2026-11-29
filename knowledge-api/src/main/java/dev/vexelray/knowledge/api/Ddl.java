package dev.vexelray.knowledge.api;

/** A schema change (slice 1 plan §2): create a table with its indexes, drop one, add a nullable column. */
public sealed interface Ddl {

    static Ddl createTable(TableDef table) {
        return new CreateTable(table);
    }

    static Ddl dropTable(String table) {
        return new DropTable(table);
    }

    static Ddl addColumn(String table, String column, ColumnType type) {
        return new AddColumn(table, column, type);
    }

    record CreateTable(TableDef table) implements Ddl {
    }

    record DropTable(String table) implements Ddl {
    }

    /** Adds a nullable column at the end. Rows stored before read it as {@code null}. */
    record AddColumn(String table, String column, ColumnType type) implements Ddl {
    }
}
