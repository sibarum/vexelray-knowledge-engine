package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.runtime.StepDaemon;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.testkit.Hosts;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Listening;
import dev.vexelray.runtime.link.Runtimes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The suites over a link (slice 5 plan W2, §1 item 2): each engine a suite opens is a {@link SuiteShard} runtime, its
 * shard on the production daemons as {@link DaemonHost}'s is, and a client runtime linked to it in this JVM; the suite
 * calls a {@link ClientEngine}, so every call is a request over the link and a reply. Registered as the testkit's
 * {@link Hosts.Host} service beside {@link DaemonHost}, and picked by {@code -Dknowledge.host=ClientHost}.
 *
 * <p>The link is in-VM by default; {@code -Dknowledge.client.over=tcp} puts it on loopback TCP and {@code uds} on a
 * Unix domain socket (W3).
 *
 * <p>Closing the engine stops the client runtime, then the server's, which closes the shard. It fails if a step failed
 * or either runtime did not close in order.
 */
public final class ClientHost implements Hosts.Host {

    /** The link's transport for the suites: {@code local}, {@code tcp} or {@code uds}. */
    static final String OVER = System.getProperty("knowledge.client.over", "local");

    /**
     * Who the suites act as (M6 plan §1 item 2): {@code admin}, the admin or owner the server is made with; {@code granted},
     * a role without {@code ADMIN} granted every table, with a permissive policy on each ({@link GrantedEngine}); or
     * {@code granted-grants}, granted every table with row security off, for the feeds (A-16).
     */
    static final String AS = System.getProperty("knowledge.client.as", "admin");

    private static final AtomicLong NEXT = new AtomicLong();

    public ClientHost() {
    }

    /** The admin a server over TCP or UDS is made with for the suites (M6, A-11): the in-VM link alone lets the owner
     * in without credentials. */
    static final String ADMIN = "suite_admin";

    /** Its password: a test's, written to a file the server reads once. */
    static final String PASSWORD = "suite admin password";

    /** The settings that make {@link #ADMIN} on a new store, at a count that keeps the suites quick. */
    static List<String> initAdmin() {
        try {
            Path file = Files.createTempFile("knowledge-init", ".txt");
            file.toFile().deleteOnExit();
            Files.writeString(file, ADMIN + "\n" + PASSWORD + "\n");
            return List.of("--knowledge.auth.init.file=" + file, "--knowledge.auth.iterations=4096");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** How a client logs in to a server over TCP or UDS: as {@link #ADMIN}; over an in-VM link, as the owner. */
    static Credentials credentials(String address) {
        return address.startsWith("local:") ? null : Credentials.password(ADMIN, PASSWORD.toCharArray());
    }

    /** A server and the client linked to it, and the client's engine, which closes both. */
    record Linked(ClientEngine engine, SuiteShardWiring server, ClientRuntimeWiring client,
                  Runtimes.Running serverRuntime) {
    }

    /** Each open engine's address, and the clients made for its roles, closed before it. */
    private static final java.util.Map<Engine, Others> OTHERS = new java.util.concurrent.ConcurrentHashMap<>();

    private record Others(String address, List<ClientEngine> engines) {
    }

    /**
     * A new client at {@code owner}'s server, logged in as {@code role} (M6): the role is given a password first, its
     * verifier made here at the least count a client takes, so the suites stay quick.
     */
    @Override
    public Engine as(Engine owner, String role) {
        if (owner instanceof GrantedEngine g) {
            owner = g.admin();
        }
        Others o = OTHERS.get(owner);
        if (o == null) {
            throw new IllegalStateException("not an engine this host opened");
        }
        String password = "pw-" + role;
        var v = dev.vexelray.knowledge.auth.Passwords.verifier(password.toCharArray(), ENTROPY,
                dev.vexelray.knowledge.auth.Passwords.MIN_ITERATIONS);
        if (!owner.security().change(new dev.vexelray.knowledge.api.security.SecurityChange.SetPassword(role, v))
                .committed()) {
            throw new dev.vexelray.knowledge.api.EngineException("could not set " + role + "'s password");
        }
        ClientRuntimeWiring wiring = new ClientRuntimeWiring();
        Runtimes.Running c = Runtimes.of(wiring).launch("--connect.server.address=" + o.address());
        if (!c.started()) {
            throw new IllegalStateException("the client runtime did not start");
        }
        ClientEngine e = ClientEngine.over(wiring, () -> {
            int status = c.stop();
            if (status != 0) {
                throw new AssertionError("a role's client runtime closed with status " + status);
            }
        }, Credentials.password(role, password.toCharArray()));
        o.engines().add(e);
        return e;
    }

    private static final dev.vexelray.knowledge.time.SecretEntropy ENTROPY =
            dev.vexelray.knowledge.time.SecretEntropy.seeded(17);

    @Override
    public Engine open(FileIO io, ShardSettings settings) throws IOException {
        String at = address(OVER);
        Engine admin = open(io, settings, at, at).engine();
        return switch (AS) {
            case "admin" -> admin;
            case "granted" -> GrantedEngine.over(this, admin, true);
            case "granted-grants" -> GrantedEngine.over(this, admin, false);
            default -> throw new IllegalArgumentException("knowledge.client.as is admin, granted or granted-grants, not "
                    + AS);
        };
    }

    /** Where the port for clients of {@code s} listens, once it does: it says first that it does not (slice 7, W7). */
    static String listening(Runtimes.Running s) {
        for (int n = 1; ; n++) {
            Listening l = s.await(Listening.TOPIC, n, java.time.Duration.ofSeconds(30)).get(n - 1);
            if (l.end().equals("clients") && !l.address().isEmpty()) {
                return l.address();
            }
        }
    }

    /** A new address over {@code over}, nobody's yet. */
    static String address(String over) {
        String name = "knowledge-suite-" + ProcessHandle.current().pid() + "-" + NEXT.incrementAndGet();
        return switch (over) {
            case "local" -> "local:" + name;
            case "tcp" -> "tcp:127.0.0.1:0";                // the port the system picks, heard as Listening (G8)
            case "uds" -> "uds:" + Path.of(System.getProperty("java.io.tmpdir"), name + ".sock");
            default -> throw new IllegalArgumentException("knowledge.client.over is local, tcp or uds, not " + over);
        };
    }

    /**
     * A loopback port free a moment ago, for a test that must know it before the server listens: a relay in front of
     * it. Otherwise the server is given port 0 and its accept end says which it bound ({@link Listening}, G8).
     */
    static int freePort() {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A server accepting clients at {@code accept}, and a client runtime connecting to {@code connect}: the same
     * address, or one that leads there, as a relay's does. Given the same address, the client connects where the
     * server's accept end says it listens, so {@code tcp:<host>:0} is the port the system picked.
     */
    static Linked open(FileIO io, ShardSettings settings, String accept, String connect, String... more)
            throws IOException {
        SuiteShardWiring server = new SuiteShardWiring();
        String key = SuiteStarter.hand(io, settings);
        Runtimes.Running s;
        try {
            List<String> args = new java.util.ArrayList<>(List.of("--suite.shard=" + key,
                    "--accept.clients.address=" + accept));
            args.addAll(initAdmin());
            args.addAll(List.of(more));
            s = Runtimes.of(server).hearing(Listening.TOPIC, LinkState.TOPIC).launch(args.toArray(String[]::new));
        } finally {
            SuiteStarter.forget(key);
        }
        if (!s.started()) {
            throw new IOException("the suite's shard runtime did not start: status " + s.status(Runtimes.CLOSE));
        }
        if (connect.equals(accept)) {
            connect = listening(s);
        }
        ClientRuntimeWiring client = new ClientRuntimeWiring();
        Runtimes.Running c = Runtimes.of(client).launch("--connect.server.address=" + connect);
        if (!c.started()) {
            int status = c.status(Runtimes.CLOSE);
            s.stop();
            throw new IOException("the client runtime did not start: status " + status);
        }
        List<StepDaemon> daemons = List.of(server.sequencerDaemon(), server.flusherDaemon(),
                server.compactorDaemon(), server.builderDaemon(), server.vectorsDaemon());
        List<ClientEngine> others = new java.util.concurrent.CopyOnWriteArrayList<>();
        ClientEngine[] self = new ClientEngine[1];
        ClientEngine engine = ClientEngine.over(client, () -> {
            OTHERS.remove(self[0]);
            for (ClientEngine other : others) {
                other.close();
            }
            int clientStatus = c.stop();
            int serverStatus = s.stop();
            for (StepDaemon d : daemons) {
                if (d.failure() != null) {
                    throw new AssertionError("the " + d.name() + " step failed on its daemon", d.failure());
                }
            }
            if (clientStatus != 0) {
                throw new AssertionError("the client runtime closed with status " + clientStatus);
            }
            if (serverStatus != 0) {
                throw new AssertionError("the suite's shard runtime closed with status " + serverStatus);
            }
        }, credentials(connect));
        self[0] = engine;
        OTHERS.put(engine, new Others(connect, others));
        return new Linked(engine, server, client, s);
    }
}
