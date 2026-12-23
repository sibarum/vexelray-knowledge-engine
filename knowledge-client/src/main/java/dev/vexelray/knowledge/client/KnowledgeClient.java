package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.runtime.host.Background;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Connects an application to a knowledge engine server (slice 5 plan §6.3, C-3):
 *
 * <pre>{@code
 * try (Engine engine = KnowledgeClient.connect("tcp:db.example:7400")) {
 *     ...
 * }
 * }</pre>
 *
 * <p>It launches the {@link ClientRuntime} in this process, in the background, and answers an engine over its link.
 * Closing the engine closes the runtime. Until then the runtime's threads keep the JVM running. A JVM that exits with
 * the engine open loses its link as a killed one does: the server abandons its open transactions.
 */
public final class KnowledgeClient {

    /** How long a connection may take to be made, the client runtime's start with it. */
    static final Duration START = Duration.ofSeconds(60);

    private static final String ADDRESS = "connect.server.address";
    /**
     * The longest wait between two rounds of the addresses. Short, as a new leader opens its port seconds after the last
     * one is lost, and no client should then be waiting for its next try.
     */
    private static final String BACKOFF = "connect.server.backoff";
    private static final String BACKOFF_DEFAULT = "250ms";

    private KnowledgeClient() {
    }

    /**
     * The engine at {@code address}: {@code tcp:<host>:<port>}, {@code uds:<path>}, or {@code local:<name>} for a
     * server in this JVM. For a shard with several replicas, all their addresses, split on commas
     * ({@code tcp:a:7400,tcp:b:7400,tcp:c:7400}): only the one that leads accepts, and they are tried in turn until one
     * does, now and whenever the link is lost. Behind a proxy that finds the one that accepts, the proxy's address alone.
     *
     * @throws EngineException if no server answers there, or it refuses this client's protocol
     */
    public static ClientEngine connect(String address) {
        return connect(address, Map.of());
    }

    /** {@link #connect(String)}, with the client runtime's {@code settings}, as its command line would give them. */
    public static ClientEngine connect(String address, Map<String, String> settings) {
        return connect(address, settings, () -> { });
    }

    /**
     * {@link #connect(String, Map)}, closing {@code after} once the client has closed, whether or not it closed in
     * order: the server an embedded engine runs. If connecting fails, {@code after} is left to the caller.
     */
    public static ClientEngine connect(String address, Map<String, String> settings, AutoCloseable after) {
        return connect(address, settings, after, null);
    }

    /**
     * The engine at {@code address}, logged in with {@code credentials} (M6 plan §6.6): a role's password or a token,
     * proved, never sent. The password is wiped once used.
     *
     * @throws EngineException if no server answers there, or the login is refused
     */
    public static ClientEngine connect(String address, dev.vexelray.knowledge.api.security.Credentials credentials) {
        return connect(address, Map.of(), () -> { }, credentials);
    }

    /**
     * {@link #connect(String, Map, AutoCloseable)}, logged in with {@code credentials}, or as the owner if null, which
     * only an in-VM address ({@code local:}) lets in (A-12).
     */
    public static ClientEngine connect(String address, Map<String, String> settings, AutoCloseable after,
                                       dev.vexelray.knowledge.api.security.Credentials credentials) {
        if (settings.containsKey(ADDRESS)) {
            throw new IllegalArgumentException(ADDRESS + " is the address connect is given");
        }
        List<String> args = new ArrayList<>(List.of("--" + ADDRESS + "=" + address));
        settings.forEach((key, value) -> args.add("--" + key + "=" + value));
        if (!settings.containsKey(BACKOFF)) {
            args.add("--" + BACKOFF + "=" + BACKOFF_DEFAULT);
        }
        ClientRuntimeWiring wiring = new ClientRuntimeWiring();
        Background client;
        try {
            client = Background.launch(wiring, START, args.toArray(String[]::new));
        } catch (IllegalStateException e) {
            throw new EngineException("could not connect to " + address + ": " + e.getMessage(), e);
        }
        return ClientEngine.over(wiring, () -> {
            try (after) {
                client.close();
            }
        }, credentials);
    }
}
