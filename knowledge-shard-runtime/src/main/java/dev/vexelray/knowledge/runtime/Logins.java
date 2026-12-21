package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.runtime.link.Peer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Who each linked client logged in as (M6 plan G3): written by {@link Sessions} when a session logs in, before it is
 * told, and read by {@link Feeds}, which hears the same peers. A client subscribes only after its {@code Welcome}, so
 * the write is seen by then. Removed when the session ends.
 */
public final class Logins {

    /**
     * A session logged in.
     *
     * @param role   the role it acts as
     * @param token  the token's id it logged in by, or null for a password or the owner
     * @param engine the shard as that role ({@link ShardEngine#as})
     */
    public record Login(String role, String token, ShardEngine engine) {
    }

    private final Map<Peer, Login> byPeer = new ConcurrentHashMap<>();

    void put(Peer peer, Login login) {
        byPeer.put(peer, login);
    }

    /** The login of {@code peer}, or null if it has not logged in, or its session has ended. */
    /** How many sessions are logged in as {@code role} (A-18's {@code sessions.max}). */
    public int count(String role) {
        int n = 0;
        for (Login l : byPeer.values()) {
            if (l.role().equals(role)) {
                n++;
            }
        }
        return n;
    }

    public Login get(Peer peer) {
        return byPeer.get(peer);
    }

    void remove(Peer peer) {
        byPeer.remove(peer);
    }

    /** Forgets the peers of the link named {@code link}: its runtime's name, as {@code LinkState} keys it. */
    void removeLink(String link) {
        byPeer.keySet().removeIf(p -> p.name().equals(link));
    }
}
