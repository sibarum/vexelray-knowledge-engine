package dev.vexelray.knowledge.txn;

/**
 * When the vector step checkpoints an index to its file (slice 4 plan §7.6): after a build or a rebuild, and
 * otherwise once {@code changes} changes have been applied since the last checkpoint, or {@code micros} of physical
 * time have passed with at least one. A checkpoint lets the log behind it go, and makes a restart load the index
 * instead of rebuilding it. Provisional defaults: 10,000 changes, 60 s.
 */
public record CheckpointPolicy(long changes, long micros) {

    public static final CheckpointPolicy DEFAULT = new CheckpointPolicy(10_000, 60_000_000L);

    public CheckpointPolicy {
        if (changes < 1 || micros < 0) {
            throw new IllegalArgumentException("checkpoint every " + changes + " changes or " + micros + " µs");
        }
    }
}
