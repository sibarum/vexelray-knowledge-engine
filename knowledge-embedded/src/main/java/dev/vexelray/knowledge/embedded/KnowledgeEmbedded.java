package dev.vexelray.knowledge.embedded;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.server.ServerWiring;
import dev.vexelray.runtime.host.Background;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The engine in an application's own JVM (slice 5 plan §6.6):
 *
 * <pre>{@code
 * try (Engine engine = KnowledgeEmbedded.start(Path.of("data"))) {
 *     ...
 * }
 * }</pre>
 *
 * <p>It is the server and the client of a remote engine, in one process: the server runtime with its shard in this
 * JVM, accepting clients at an in-VM address of its own, and one client connected there. So an application moves
 * between the two by changing this call for {@link KnowledgeClient#connect(String)}.
 *
 * <p>Closing the engine closes the client, then the server, which closes the shard. Until then the runtimes' threads
 * keep the JVM running. A JVM that exits with the engine open is a killed one to the shard: every acknowledged commit
 * is there when it next opens.
 */
public final class KnowledgeEmbedded {

    /** How long the server may take to start: its shard recovers its log first. */
    static final Duration START = Duration.ofMinutes(5);

    private static final String DIR = "knowledge.dir";
    private static final String PLACEMENT = "spawn.shard.in";
    private static final String ADDRESS = "accept.clients.address";
    private static final String PEERS = "accept.peers.address";

    private static final AtomicLong NEXT = new AtomicLong();

    private KnowledgeEmbedded() {
    }

    /**
     * The engine whose shard is in {@code dir}, created if it is not there, with the default settings. Its session is
     * the store's owner, {@code $owner}, unrestricted and without credentials (M6, A-12).
     */
    public static Engine start(Path dir) {
        return start(Map.of(DIR, dir.toString()));
    }

    /**
     * The engine whose shard is in {@code dir}, its session logged in with {@code credentials}: a lesser role, so an
     * application can try its own grants and policies (A-12). The password is wiped once used.
     *
     * @throws EngineException if the server does not start, or the login is refused
     */
    public static Engine start(Path dir, Credentials credentials) {
        return start(Map.of(DIR, dir.toString()), credentials);
    }


    /**
     * The engine with the server's {@code settings}, as its command line would give them: {@code knowledge.dir} and
     * the rest. Where the shard runs and where the server listens are this class's to set.
     *
     * @throws EngineException if the server or its shard does not start
     */
    public static Engine start(Map<String, String> settings) {
        return start(settings, null);
    }

    /** {@link #start(Map)}, logged in with {@code credentials}, or as the owner if null. */
    public static Engine start(Map<String, String> settings, Credentials credentials) {
        for (String own : List.of(PLACEMENT, ADDRESS, PEERS)) {
            if (settings.containsKey(own)) {
                throw new IllegalArgumentException(own + " is not an embedded engine's to set");
            }
        }
        String at = "local:knowledge-embedded-" + NEXT.incrementAndGet();
        // No replica connects to an embedded engine, so the end for them opens no port either.
        List<String> args = new ArrayList<>(List.of("--" + PLACEMENT + "=same", "--" + ADDRESS + "=" + at,
                "--" + PEERS + "=" + at + "-peers"));
        settings.forEach((key, value) -> args.add("--" + key + "=" + value));
        Background server;
        try {
            server = Background.launch(new ServerWiring(), START, args.toArray(String[]::new));
        } catch (IllegalStateException e) {
            throw new EngineException("the embedded server did not start: " + e.getMessage(), e);
        }
        try {
            return KnowledgeClient.connect(at, Map.of(), server, credentials);
        } catch (RuntimeException e) {
            try {
                server.close();
            } catch (RuntimeException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }
}
