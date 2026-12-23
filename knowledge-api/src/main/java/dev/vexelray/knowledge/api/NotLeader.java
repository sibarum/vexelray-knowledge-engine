package dev.vexelray.knowledge.api;

/**
 * This replica does not lead the shard, or stopped leading before it had an answer (slice 7 plan §6.4, N-10). What was
 * open has ended; it can be done again at the replica that leads.
 */
public final class NotLeader extends EngineException {

    private final boolean inDoubt;

    /** @param inDoubt see {@link #inDoubt()} */
    public NotLeader(String message, boolean inDoubt) {
        super(message);
        this.inDoubt = inDoubt;
    }

    /**
     * Whether it answers a commit that may yet be committed, since it was on its way to the other replicas: settle it
     * by its idempotency key before doing it again. False if nothing of what was asked can have happened.
     */
    public boolean inDoubt() {
        return inDoubt;
    }
}
