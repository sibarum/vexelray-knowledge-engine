package dev.vexelray.knowledge.api;

import java.time.Duration;

/**
 * How {@link Engine#run} runs a transaction.
 *
 * @param txn    how each attempt begins
 * @param within for how long it goes on beginning again. An attempt under way then is still finished
 */
public record RunOptions(TxnOptions txn, Duration within) {

    /** For how long it tries unless told: as long as a call over a link waits. */
    public static final Duration WITHIN = Duration.ofSeconds(60);

    public RunOptions {
        if (txn.trustedSnapshot() != null) {
            throw new IllegalArgumentException("a transaction run again needs a new snapshot, so it cannot be given one");
        }
        if (within.isNegative()) {
            throw new IllegalArgumentException("a time limit below zero: " + within);
        }
    }

    /** Ordinary {@code SNAPSHOT} transactions, for at most {@link #WITHIN}. */
    public static RunOptions snapshot() {
        return of(TxnOptions.snapshot());
    }

    /** Transactions begun with {@code txn}, for at most {@link #WITHIN}. */
    public static RunOptions of(TxnOptions txn) {
        return new RunOptions(txn, WITHIN);
    }

    /** The same, for at most {@code within}. */
    public RunOptions within(Duration within) {
        return new RunOptions(txn, within);
    }
}
