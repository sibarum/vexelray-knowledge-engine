package dev.vexelray.knowledge.api;

/**
 * How a transaction begins. The trust and priority flags are the caller's privileges; the server and auth slices
 * will fill them from the session.
 *
 * @param isolation the isolation level
 * @param trustedSnapshot a trusted client's own snapshot, or {@code null} for the server's now
 * @param trusted   whether the client holds {@code TRUSTED_CLOCK}: its snapshot and commit stamps are honoured
 * @param priority  whether it holds {@code COMMIT_PRIORITY}: first in rank (architecture.md §6.4)
 */
public record TxnOptions(Isolation isolation, Timestamp trustedSnapshot, boolean trusted, boolean priority) {

    public TxnOptions {
        if (isolation == null) {
            throw new IllegalArgumentException("no isolation level");
        }
        if (trustedSnapshot != null && !trusted) {
            throw new IllegalArgumentException("only a trusted client chooses its snapshot");
        }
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

    public TxnOptions withPriority() {
        return new TxnOptions(isolation, trustedSnapshot, trusted, true);
    }
}
