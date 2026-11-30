package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.txn.Catalog;

import java.util.ArrayList;
import java.util.List;

/**
 * The columns of a source a query binds: an entity table's, in stored order, or a projection's. An entity source also
 * has its entity ID, named {@code id} unless the table has a column of that name.
 *
 * @param names its columns' names
 * @param types their types
 * @param table the entity table, or {@code null} for a projection
 */
public record Shape(List<String> names, List<ColumnType> types, Catalog.Table table) {

    /** The name of an entity source's ID, when no column takes it. */
    public static final String ID = "id";

    public Shape {
        names = List.copyOf(names);
        types = List.copyOf(types);
    }

    /** An entity table's rows. */
    public static Shape of(Catalog.Table t) {
        List<String> names = new ArrayList<>();
        List<ColumnType> types = new ArrayList<>();
        for (ColumnDef c : t.def().columns()) {
            names.add(c.name());
            types.add(c.type());
        }
        return new Shape(names, types, t);
    }

    /** Whether the rows are entities, with IDs. */
    public boolean entity() {
        return table != null;
    }

    /** The position of {@code column}; -1 for an entity's ID; -2 if there is no such column. */
    public int index(String column) {
        int i = names.indexOf(column);
        if (i >= 0) {
            return i;
        }
        return entity() && column.equals(ID) ? -1 : -2;
    }

    /** The type of {@code column}, or {@code null} if there is none. */
    public ColumnType type(String column) {
        int i = index(column);
        return i >= 0 ? types.get(i) : i == -1 ? ColumnType.ID : null;
    }
}
