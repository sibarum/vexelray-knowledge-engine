package dev.vexelray.knowledge.txn;

/**
 * How a replica leads (slice 7 plan N-4, N-17).
 *
 * @param leaseMicros how far ahead a lease reaches, {@code knowledge.replica.lease}. The leader serves no read above
 *                    its lease, and another leader waits it out before it commits
 * @param batches     how many batches of commits may be on their way to be committed at once,
 *                    {@code knowledge.replica.batches}
 * @param keepBytes   how much log is kept for a replica that is behind (N-8). Past that it is sent a copy
 * @param heartbeatMillis   how often a leader is heard at least
 * @param electionMinMillis how long a replica hears no leader before it asks for votes: a random time from this
 * @param electionMaxMillis to this
 * @param slowMillis        a batch that waits longer than this for its majority, or a read for a lease, is reported,
 *                          {@code knowledge.replica.slow}
 */
public record ReplicaSettings(long leaseMicros, int batches, long keepBytes, long heartbeatMillis,
                              long electionMinMillis, long electionMaxMillis, long slowMillis) {

    /** 3 s, 8 batches, 1 GiB, 100 ms, 1 to 2 s. */
    public static final ReplicaSettings DEFAULT = new ReplicaSettings(3_000_000L, 8);

    public ReplicaSettings {
        if (leaseMicros < 1_000 || batches < 1 || keepBytes < 0 || slowMillis < 1) {
            throw new IllegalArgumentException("knowledge.replica: a lease of " + leaseMicros + " microseconds, "
                    + batches + " batches at once, " + keepBytes + " bytes of log kept, slow after " + slowMillis
                    + " ms");
        }
    }

    /** With 100 ms being slow. */
    public ReplicaSettings(long leaseMicros, int batches, long keepBytes, long heartbeatMillis, long electionMinMillis,
                           long electionMaxMillis) {
        this(leaseMicros, batches, keepBytes, heartbeatMillis, electionMinMillis, electionMaxMillis, 100);
    }

    /** With the default log kept and election times. */
    public ReplicaSettings(long leaseMicros, int batches) {
        this(leaseMicros, batches, 1L << 30, 100, 1_000, 2_000);
    }
}
