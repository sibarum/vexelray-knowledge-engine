package dev.vexelray.knowledge.api;

/**
 * What deleting an entity does to the rows that refer to it (architecture.md §4.2, slice 2 plan §7.4). Each has a
 * fixed code in the catalog, never its ordinal.
 */
public enum DeleteRule {

    /** The delete is refused while anything refers to the entity: the default. */
    RESTRICT(1),

    /** Every row referring to it is deleted too, in the same transaction, and so on down. */
    CASCADE(2),

    /** Every row referring to it has the reference set to {@code null}; the column must be nullable. */
    SET_NULL(3);

    private final int code;

    DeleteRule(int code) {
        this.code = code;
    }

    /** Its code in the catalog. */
    public int code() {
        return code;
    }

    /**
     * The rule with this code.
     *
     * @throws IllegalArgumentException if there is none
     */
    public static DeleteRule ofCode(int code) {
        for (DeleteRule r : values()) {
            if (r.code == code) {
                return r;
            }
        }
        throw new IllegalArgumentException("no delete rule has code " + code);
    }
}
