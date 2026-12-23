package dev.vexelray.knowledge.runtime;

/**
 * A copy of the leader's segments has taken the place of this replica's store (slice 7 plan N-8). The process ends by
 * it, at once and with a status that says that it failed, since everything in it was made from the old store; and
 * whatever started it starts it again on the new one: the server its shard, or a service manager the server.
 */
public final class StoreReplaced extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StoreReplaced(String message) {
        super(message);
    }
}
