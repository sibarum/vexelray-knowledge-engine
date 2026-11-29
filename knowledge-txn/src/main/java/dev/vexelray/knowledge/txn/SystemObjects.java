package dev.vexelray.knowledge.txn;

/**
 * Object ids the engine reserves for its own tables. User tables and indexes number from {@link #FIRST_USER}.
 * Everything is a row (architecture.md §1): the catalog, the ID generator's reservation and the decided idempotency
 * keys are rows too, so they survive the log segments that first held them being deleted after a flush.
 */
public final class SystemObjects {

    /** {@code $table}: each table's definition, keyed by its id. */
    public static final int TABLE = 1;

    /** {@code $sequence}: the next object id. */
    public static final int SEQUENCE = 4;

    /** {@code $idempotency}: each decided idempotency key, when it was decided and how. */
    public static final int IDEMPOTENCY = 5;

    /** {@code $generator}: the ID generator's id and how far ahead it has reserved timestamps. */
    public static final int GENERATOR = 6;

    /** The first id a user table or index gets. */
    public static final int FIRST_USER = 16;

    private SystemObjects() {
    }
}
