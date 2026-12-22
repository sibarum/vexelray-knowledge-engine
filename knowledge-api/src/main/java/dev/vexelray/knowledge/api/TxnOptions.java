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
 */
public record TxnOptions(Isolation isolation, Timestamp trustedSnapshot, boolean trusted, boolean priority,
                         List<Claim> claims) {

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
        return new TxnOptions(isolation, trustedSnapshot, trusted, true, List.of(claims));
    }
}
