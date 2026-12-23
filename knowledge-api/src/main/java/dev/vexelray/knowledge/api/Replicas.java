package dev.vexelray.knowledge.api;

import java.util.List;

/**
 * A shard's replicas, for its administrator: {@link Engine#replicas()}. Which there are is set by the offline tool,
 * while they are stopped.
 */
public interface Replicas {

    /**
     * The replicas, by number, as the leader knows them; one, which leads, if the shard is not replicated.
     *
     * @throws dev.vexelray.knowledge.api.security.AccessDenied without {@code ADMIN}
     */
    List<ReplicaInfo> list();

    /**
     * Has the leader hand its lead over, so that its process can be stopped for a while: a planned failover. It is
     * recorded in the audit. The leader stops at once, and what was open on it ends, as after any change of leader
     * ({@link NotLeader}, {@link SessionLost}); clients go to the new leader by themselves, which begins to serve once the
     * old one's lease is over, at most {@code knowledge.replica.lease} and {@code knowledge.maxOffset} later. If the new
     * one does not take the lead, the old one goes on.
     *
     * @param to the number of the replica that is to lead, or 0 for the one furthest along
     * @return the number of the one that is to lead
     * @throws dev.vexelray.knowledge.api.security.AccessDenied without {@code ADMIN}
     * @throws EngineException if that replica cannot take the lead: it is not there, does not answer, or is too far
     *                         behind. Nothing has changed then
     */
    int handOver(int to);
}
