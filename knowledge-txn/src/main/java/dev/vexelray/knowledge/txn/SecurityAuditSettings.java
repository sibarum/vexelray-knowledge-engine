package dev.vexelray.knowledge.txn;

/**
 * How the security audit keeps its records (M6 plan A-14).
 *
 * @param retentionMicros how long a record is kept, {@code knowledge.audit.retention}; older ones are pruned
 * @param everyUse        whether every transaction's use of a privilege is recorded
 *                        ({@code knowledge.audit.privileges=all}), not only each session's first
 */
public record SecurityAuditSettings(long retentionMicros, boolean everyUse) {

    /** Thirty days, and each session's first use of a privilege. */
    public static final SecurityAuditSettings DEFAULT = new SecurityAuditSettings(30L * 24 * 3600 * 1_000_000L, false);

    public SecurityAuditSettings {
        if (retentionMicros <= 0) {
            throw new IllegalArgumentException("knowledge.audit.retention is more than nothing, not " + retentionMicros
                    + " microseconds");
        }
    }
}
