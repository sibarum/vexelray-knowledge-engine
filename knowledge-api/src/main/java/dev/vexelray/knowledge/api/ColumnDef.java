package dev.vexelray.knowledge.api;

/**
 * A column of a table: its name, type and whether it may hold {@code null}.
 *
 * @param name    the column's name, unique in its table
 * @param type    the type of its values
 * @param notNull whether every row must have a value
 */
public record ColumnDef(String name, ColumnType type, boolean notNull) {

    public ColumnDef {
        Names.check("column", name);
        if (type == null) {
            throw new IllegalArgumentException("column " + name + " has no type");
        }
    }

    /**
     * Checks that {@code value} may be stored in this column.
     *
     * @return {@code value}
     * @throws IllegalArgumentException if it is of the wrong type, or {@code null} in a {@code NOT NULL} column
     */
    public Object check(Object value) {
        if (value == null && notNull) {
            throw new IllegalArgumentException("column " + name + " is NOT NULL");
        }
        try {
            return type.check(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("column " + name + ": " + e.getMessage(), e);
        }
    }
}
