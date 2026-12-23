package dev.vexelray.knowledge.txn;

/** The way to the other replicas. A message may be lost: the replica sends again what matters. */
public interface Peers {

    /** For a shard with one replica. */
    Peers NONE = m -> {
        throw new IllegalStateException("there is nobody to send to: " + m);
    };

    /** Sends {@code message} to {@link PeerMessage#to}, or drops it. Never blocks. */
    void send(PeerMessage message);
}
