package dev.vexelray.knowledge.txn;

/**
 * The limits on priority transactions (slice 6 plan P-6). One that goes over is aborted with a reason. The other limit,
 * on what it writes, is any commit's: one log record.
 *
 * @param rows      the most rows one may claim, {@code knowledge.priority.rows}; a table or subtree counts those in it
 * @param max       the most open at once, {@code knowledge.priority.max}
 * @param ageMicros how long one may stay open, {@code knowledge.priority.age}
 */
public record PrioritySettings(long rows, int max, long ageMicros) {

    /** 100,000 rows, 4 at once, an hour. */
    public static final PrioritySettings DEFAULT = new PrioritySettings(100_000, 4, 3_600_000_000L);

    public PrioritySettings {
        if (rows < 1 || max < 0 || ageMicros < 1) {
            throw new IllegalArgumentException("knowledge.priority: " + rows + " rows, " + max + " at once, "
                    + ageMicros + " microseconds");
        }
    }
}
