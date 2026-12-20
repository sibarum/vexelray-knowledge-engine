package dev.vexelray.knowledge.txn;

/**
 * Object ids the engine reserves for its own tables. User tables and indexes number from {@link #FIRST_USER}.
 * Everything is a row (architecture.md §1): the catalog, the ID generator's reservation and the decided idempotency
 * keys are rows too, so they survive the log segments that first held them being deleted after a flush.
 */
public final class SystemObjects {

    /** {@code $table}: each table's definition, keyed by its id. */
    public static final int TABLE = 1;

    /** {@code $role}: each role, keyed by name (M6 plan §6.1). */
    public static final int ROLE = 2;

    /** {@code $member}: each membership, keyed by member and role (M6 plan §6.1). */
    public static final int MEMBER = 3;

    /** {@code $sequence}: the next object id. */
    public static final int SEQUENCE = 4;

    /** {@code $idempotency}: each decided idempotency key, when it was decided and how. */
    public static final int IDEMPOTENCY = 5;

    /** {@code $generator}: the ID generator's id and how far ahead it has reserved timestamps. */
    public static final int GENERATOR = 6;

    /** {@code $build}: each online index or check build in progress, its snapshot and how far it has got. */
    public static final int BUILD = 7;

    /** {@code $graph}: each graph's definition, keyed by its name (slice 3 plan §7.3). */
    public static final int GRAPH = 8;

    /** {@code $embedding}: each embedding space's definition and state, keyed by its key (slice 4 plan §7.2). */
    public static final int EMBEDDING = 9;

    /** {@code $grant}: each grant, keyed by table, role, column and action (M6 plan §6.1). */
    public static final int GRANT = 10;

    /** {@code $policy}: each row policy, keyed by table and name (M6 plan §6.1). */
    public static final int POLICY = 11;

    /** {@code $credential}: SCRAM verifiers and token hashes, keyed by role (M6 plan A-9). Written from W4. */
    public static final int CREDENTIAL = 12;

    /** {@code $audit}: the security audit (M6 plan A-14). Written from W5. */
    public static final int AUDIT = 13;

    /** The first id a user table or index gets. */
    public static final int FIRST_USER = 16;

    private SystemObjects() {
    }
}
