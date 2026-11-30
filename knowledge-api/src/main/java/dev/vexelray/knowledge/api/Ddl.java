package dev.vexelray.knowledge.api;

/**
 * A schema change (slice 1 plan §2): create a table with its indexes, drop one, add a nullable column; and (slice 2
 * plan §7.7) add an index or a check to a table that may already hold rows, built online.
 */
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

    static Ddl addIndex(String table, IndexDef index) {
        return new AddIndex(table, index);
    }

    static Ddl addCheck(String table, CheckDef check) {
        return new AddCheck(table, check);
    }

    record CreateTable(TableDef table) implements Ddl {
    }

    record DropTable(String table) implements Ddl {
    }

    /** Adds a nullable column at the end. Rows stored before read it as {@code null}. */
    record AddColumn(String table, String column, ColumnType type) implements Ddl {
    }

    /**
     * Adds an index, built online: maintained by every commit from the change on, filled for the rows already there,
     * then used. A unique index the rows break is dropped again, and the change ends {@code ConstraintViolated}.
     */
    record AddIndex(String table, IndexDef index) implements Ddl {
    }

    /** Adds a check, enforced from the change on and then checked over the rows already there. */
    record AddCheck(String table, CheckDef check) implements Ddl {
    }
}
