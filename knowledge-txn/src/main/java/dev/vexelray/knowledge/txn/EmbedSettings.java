package dev.vexelray.knowledge.txn;

/**
 * The limits on filling asynchronous embedding versions (slice 6 plan P-9, P-11, P-15).
 *
 * @param pending     the most entities without their current vector remembered for each version,
 *                    {@code knowledge.embed.pending}; past it, the version's tables are read again instead
 * @param leaseMicros how long work taken is kept from others, {@code knowledge.embed.lease}
 * @param inflight    the most vectors out for work or being written for each version, {@code knowledge.embed.inflight}
 */
public record EmbedSettings(int pending, long leaseMicros, int inflight) {

    /** 100,000 entities, 60 s, 256 vectors. */
    public static final EmbedSettings DEFAULT = new EmbedSettings(100_000, 60_000_000L, 256);

    public EmbedSettings {
        if (pending < 1 || leaseMicros < 1 || inflight < 1) {
            throw new IllegalArgumentException("knowledge.embed: " + pending + " pending, a lease of " + leaseMicros
                    + " microseconds, " + inflight + " in flight");
        }
    }
}
