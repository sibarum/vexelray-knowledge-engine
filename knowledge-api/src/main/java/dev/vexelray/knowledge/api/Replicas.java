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
}
