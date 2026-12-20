package dev.vexelray.knowledge.api.security;

/** What a grant allows on a table or a column, and what a row policy applies to (M6 plan A-4, A-6). */
public enum Action {

    /** Reading rows. On a column: naming it in a query. */
    SELECT,

    /** Inserting rows. Table grants only. */
    INSERT,

    /** Updating rows. On a column: changing it. */
    UPDATE,

    /** Deleting rows. Table grants only. */
    DELETE;

    /** Whether a grant of this action may name one column. */
    public boolean onColumns() {
        return this == SELECT || this == UPDATE;
    }
}
