package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.PeerMessage;
import dev.vexelray.knowledge.txn.Peers;

/**
 * The shard's way to the other replicas. The shard is opened before any daemon is built, and the links belong to the
 * {@link Replicator}, which takes this over as it is made. What is sent before is dropped, as anything between replicas
 * may be.
 */
public final class ReplicaLinks implements Peers {

    /** The key shared with them; {@code null} for a shard with one replica. */
    final PeerKey key;
    private volatile Peers to = Peers.NONE;

    ReplicaLinks(PeerKey key) {
        this.key = key;
    }

    void through(Peers links) {
        to = links;
    }

    @Override
    public void send(PeerMessage message) {
        to.send(message);
    }
}
