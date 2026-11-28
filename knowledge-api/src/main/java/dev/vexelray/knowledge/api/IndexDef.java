package dev.vexelray.knowledge.api;

import java.util.HashSet;
import java.util.List;

/**
 * A secondary index on a table: the columns it orders rows by, and whether two rows may share a key. A natural key
 * (an email address, an ISBN) is a unique index; the row's identity is always its entity ID.
 *
 * @param name    the index's name, unique in its table
 * @param columns the indexed columns, most significant first; at least one, none twice
 * @param unique  whether at most one row may have each key
 */
public record IndexDef(String name, List<String> columns, boolean unique) {

    public IndexDef {
        Names.check("index", name);
        columns = List.copyOf(columns);
        if (columns.isEmpty()) {
            throw new IllegalArgumentException("index " + name + " has no columns");
        }
        if (new HashSet<>(columns).size() != columns.size()) {
            throw new IllegalArgumentException("index " + name + " names a column twice: " + columns);
        }
    }
}
