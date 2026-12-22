package dev.vexelray.knowledge.api;

import java.util.List;

/**
 * How a transaction begins. What it asks for beyond the ordinary needs a privilege of its role.
 *
 * @param isolation the isolation level
 * @param trustedSnapshot a trusted client's own snapshot, or {@code null} for the server's now
 * @param trusted   whether the client holds {@code TRUSTED_CLOCK}: its snapshot and commit stamps are honoured
 * @param priority  whether it is a priority transaction (architecture.md §7.3), which needs {@code COMMIT_PRIORITY}:
 *                  it claims what it writes, so no other commit can make it fail, and it has no deadline. It reads
 *                  at one snapshot, taken by the engine
 * @param claims    what a priority transaction claims as it begins; its later writes claim as they are made
 * @param covering  the asynchronous embedding version it waits for as it begins ({@link #covering(String)}), or
 *                  {@code null}
 */
public record TxnOptions(Isolation isolation, Timestamp trustedSnapshot, boolean trusted, boolean priority,
                         List<Claim> claims, String covering) {

    public TxnOptions {
        if (isolation == null) {
            throw new IllegalArgumentException("no isolation level");
        }
        if (trustedSnapshot != null && !trusted) {
            throw new IllegalArgumentException("only a trusted client chooses its snapshot");
        }
        claims = List.copyOf(claims);
        if (priority && (isolation != Isolation.SNAPSHOT || trustedSnapshot != null)) {
            throw new IllegalArgumentException("a priority transaction reads at one snapshot, which the engine takes"
                    + " once its claims are granted");
        }
        if (!priority && !claims.isEmpty()) {
            throw new IllegalArgumentException("only a priority transaction claims");
        }
        if (covering != null && trustedSnapshot != null) {
            throw new IllegalArgumentException("waiting for a version's coverage comes before the snapshot, so it cannot"
                    + " be asked for with a snapshot already chosen");
        }
    }

    /** With no version to wait for. */
    public TxnOptions(Isolation isolation, Timestamp trustedSnapshot, boolean trusted, boolean priority,
                      List<Claim> claims) {
        this(isolation, trustedSnapshot, trusted, priority, claims, null);
    }

    /** With no claims to begin with. */
    public TxnOptions(Isolation isolation, Timestamp trustedSnapshot, boolean trusted, boolean priority) {
        this(isolation, trustedSnapshot, trusted, priority, List.of());
    }

    /** {@code SNAPSHOT} at the server's now: the default. */
    public static TxnOptions snapshot() {
        return new TxnOptions(Isolation.SNAPSHOT, null, false, false);
    }

    /** {@code READ_COMMITTED}: a fresh snapshot per statement. */
    public static TxnOptions readCommitted() {
        return new TxnOptions(Isolation.READ_COMMITTED, null, false, false);
    }

    /** A trusted client's {@code SNAPSHOT} transaction at its own timestamp. */
    public static TxnOptions trustedAt(Timestamp snapshot) {
        return new TxnOptions(Isolation.SNAPSHOT, snapshot, true, false);
    }

    /**
     * A priority transaction that claims {@code claims} as it begins, all or none (architecture.md §7.3). Beginning it
     * throws {@link WriteRefused} if another has claimed any of it.
     */
    public TxnOptions withPriority(Claim... claims) {
        return new TxnOptions(isolation, trustedSnapshot, trusted, true, List.of(claims), covering);
    }

    /**
     * Waits, as the transaction begins, until every entity committed before the call has its current vector in {@code
     * space}, and only then takes the snapshot (architecture.md §5.5). So a search of that version misses nothing written
     * before the call, unless it was changed again since. Beginning it throws, saying how far the version is covered, if
     * that takes longer than the engine waits (30 s by default). Without it, a search reads the vectors there are.
     *
     * @param space a version, as {@code doc@v2}, or a base for its default one, as {@code doc}. A synchronous version is
     *              always covered, so there is nothing to wait for
     */
    public TxnOptions covering(String space) {
        return new TxnOptions(isolation, trustedSnapshot, trusted, priority, claims, space);
    }
}
