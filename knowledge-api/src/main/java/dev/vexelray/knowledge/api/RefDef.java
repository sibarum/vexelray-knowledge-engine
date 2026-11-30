package dev.vexelray.knowledge.api;

/**
 * A reference: a column of type {@link ColumnType#ID} whose values are entity IDs of rows of {@code target}, a foreign
 * key (slice 2 plan §7.4). A value must name a row of the target that exists, and its classifier must be the
 * target's; deleting a referenced row follows {@code onDelete}. The table gets a non-unique reverse index on the
 * column ({@link TableDef#reverseIndex}), which finds the rows referring to an entity.
 *
 * @param column   the referring column, of type {@code id}
 * @param target   the referenced table's name; may be the table itself
 * @param onDelete what deleting a referenced row does
 */
public record RefDef(String column, String target, DeleteRule onDelete) {

    public RefDef {
        Names.check("column", column);
        Names.check("table", target);
        if (onDelete == null) {
            throw new IllegalArgumentException("reference " + column + " has no delete rule");
        }
    }
}
