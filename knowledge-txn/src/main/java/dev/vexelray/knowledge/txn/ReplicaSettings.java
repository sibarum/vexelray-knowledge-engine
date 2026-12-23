package dev.vexelray.knowledge.txn;

/**
 * How a replica leads (slice 7 plan N-4, N-17).
 *
 * @param leaseMicros how far ahead a lease reaches, {@code knowledge.replica.lease}. The leader serves no read above
 *                    its lease, and another leader waits it out before it commits
 * @param batches     how many batches of commits may be on their way to be committed at once,
 *                    {@code knowledge.replica.batches}
 */
public record ReplicaSettings(long leaseMicros, int batches) {

    /** 3 s, 8 batches. */
    public static final ReplicaSettings DEFAULT = new ReplicaSettings(3_000_000L, 8);

    public ReplicaSettings {
        if (leaseMicros < 1_000 || batches < 1) {
            throw new IllegalArgumentException("knowledge.replica: a lease of " + leaseMicros + " microseconds, "
                    + batches + " batches at once");
        }
    }
}
