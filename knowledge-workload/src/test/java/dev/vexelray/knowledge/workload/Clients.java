package dev.vexelray.knowledge.workload;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client acceptance binary against the server binary (slice 5 plan §1 item 8), each given as its command: the
 * workload over UDS and TCP and embedded, and the kill test with the writer in the client's process.
 */
final class Clients {

    private Clients() {
    }

    /** The admin each server is made with (M6, A-11), and the client binary logs in as by its environment. */
    static final String ADMIN = "workload_admin";
    static final String PASSWORD = "workload admin password";

    private static Path init;

    /** The file a server makes its first admin from: made once. */
    static synchronized Path init() throws IOException {
        if (init == null) {
            init = java.nio.file.Files.createTempFile("knowledge-init", ".txt");
            init.toFile().deleteOnExit();
            java.nio.file.Files.writeString(init, ADMIN + "\n" + PASSWORD + "\n");
        }
        return init;
    }

    /** The client binary, logging in as the admin by {@code KNOWLEDGE_ROLE} and {@code KNOWLEDGE_PASSWORD}. */
    static ProcessBuilder loggingIn(List<String> command) {
        ProcessBuilder b = new ProcessBuilder(command).redirectErrorStream(true);
        b.environment().put(ClientWorkload.ROLE, ADMIN);
        b.environment().put(ClientWorkload.PASSWORD, PASSWORD);
        return b;
    }

    /** The server binary, running with its shard as a child process, and what it has printed. */
    record Server(Process process, Kill.Output output, String at) implements AutoCloseable {

        /** Starts it on {@code dir}, listening at {@code at}, and waits for its shard to open. */
        static Server start(List<String> program, Path dir, String at, String... settings) throws Exception {
            List<String> command = new ArrayList<>(program);
            // A small memtable, so a run flushes and compacts, as the workload's own settings have it do.
            command.addAll(List.of("--knowledge.dir=" + dir, "--accept.clients.address=" + at,
                    "--knowledge.store.memtableBytes=32768", "--knowledge.store.blockBytes=2048",
                    "--knowledge.auth.init.file=" + init(), "--knowledge.auth.iterations=4096"));
            command.addAll(List.of(settings));
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            Server s = new Server(p, new Kill.Output(p), at);
            try {
                while (!s.output.next().startsWith("shard shard OPEN")) {
                    // its log, and the link's states
                }
            } catch (Throwable t) {
                s.close();
                throw t;
            }
            return s;
        }

        /** Kills the server and its shard: the next server on the directory recovers. */
        @Override
        public void close() throws Exception {
            List<ProcessHandle> tree = new ArrayList<>(process.descendants().toList());
            tree.add(process.toHandle());
            tree.forEach(ProcessHandle::destroyForcibly);
            for (ProcessHandle p : tree) {
                p.onExit().get(1, TimeUnit.MINUTES);
            }
        }
    }

    /** A new address over {@code over}, nobody's yet. A socket's path is kept short: some systems allow 100 bytes. */
    static String address(String over) throws IOException {
        if (over.equals("uds")) {
            return "uds:" + Path.of(System.getProperty("java.io.tmpdir"), "kcw-" + ProcessHandle.current().pid() + "-"
                    + Long.toString(System.nanoTime(), 36) + ".sock");
        }
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return "tcp:127.0.0.1:" + s.getLocalPort();
        }
    }

    /** Runs one phase, which must print its result and exit 0 within two minutes. Answers what it found. */
    static String run(List<String> client, String engine, String part, String phase) throws Exception {
        List<String> command = new ArrayList<>(client);
        command.addAll(List.of(engine, part, phase));
        return run(loggingIn(command), engine, part, phase);
    }

    /** Runs one phase as {@code b} starts it. */
    static String run(ProcessBuilder b, String engine, String part, String phase) throws Exception {
        Process p = b.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        noPassword("the client", out);
        assertTrue(p.waitFor(2, TimeUnit.MINUTES), "the client did not finish");
        assertEquals(0, p.exitValue(), part + " " + phase + " on " + engine + ":\n" + out);
        String prefix = "ok " + part + " " + phase + " ";
        return out.lines().filter(l -> l.startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("no result line for " + part + " " + phase + ":\n" + out))
                .substring(prefix.length());
    }

    /** M6 plan §1 item 6, on the binaries: the password the server is made with, and the client logs in with, is in
     * nothing either prints, nor in hex or base64. */
    static void noPassword(String who, String printed) {
        byte[] p = PASSWORD.getBytes(StandardCharsets.UTF_8);
        for (String form : List.of(PASSWORD, java.util.HexFormat.of().formatHex(p),
                java.util.Base64.getEncoder().withoutPadding().encodeToString(p))) {
            assertTrue(!printed.contains(form), () -> who + " printed the password:\n" + printed);
        }
    }

    /** Every part's three phases, each part on its own shard, each phase on a server started since the last. */
    static void runsTheWorkload(List<String> server, List<String> client, Path dir, String over) throws Exception {
        for (var part : WorkloadTest.FOUND.entrySet()) {
            for (int phase = 1; phase <= 3; phase++) {
                try (Server s = Server.start(server, dir.resolve(part.getKey()), address(over))) {
                    assertEquals(part.getValue().get(phase - 1),
                            run(client, s.at(), part.getKey(), Integer.toString(phase)));
                    noPassword("the server", s.output().printed());
                }
            }
        }
    }

    /** The same with no server: each phase an embedded engine in the client's process. */
    static void runsTheWorkloadEmbedded(List<String> client, Path dir) throws Exception {
        for (var part : WorkloadTest.FOUND.entrySet()) {
            for (int phase = 1; phase <= 3; phase++) {
                assertEquals(part.getValue().get(phase - 1), run(client, "embedded:" + dir.resolve(part.getKey()),
                        part.getKey(), Integer.toString(phase)));
            }
        }
    }

    /**
     * Slice R's kill test with the writer in the client's process, killed instead of the shard. Each round a client
     * commits as fast as it can and is killed; the server stays up, and the next client numbers on from what survived.
     * Then the check, through a client, finds every acknowledged row in whole commits, on that server and on one
     * started again on its files.
     */
    static void killAndVerify(List<String> server, List<String> client, Path dir, String over, int kills, int acks)
            throws Exception {
        long lastAcked = -1;
        try (Server s = Server.start(server, dir, address(over))) {
            for (int round = 0; round < kills; round++) {
                List<String> write = new ArrayList<>(client);
                write.addAll(List.of(s.at(), "kill", "write"));
                Process p = loggingIn(write).start();
                Kill.Output out = new Kill.Output(p);
                try {
                    for (int seen = 0; seen < acks; ) {
                        String line = out.next();
                        assertTrue(!line.startsWith("failed"), out::printed);
                        if (line.startsWith("acked ")) {
                            long n = Long.parseLong(line.substring("acked ".length()));
                            assertTrue(n > lastAcked, n + " acknowledged after " + lastAcked);
                            lastAcked = n;
                            seen++;
                        }
                    }
                } finally {
                    p.destroyForcibly();                    // mid-workload: it is committing as fast as it can
                    assertTrue(p.waitFor(1, TimeUnit.MINUTES), "the client did not die");
                }
                assertTrue(s.process().isAlive(), () -> "the server went with its client:\n" + s.output().printed());
            }
            verify(client, s.at(), lastAcked);
            assertEquals(1, s.output().printed().lines().filter(l -> l.startsWith("shard shard OPEN")).count(),
                    "the shard never restarted");
        }
        try (Server s = Server.start(server, dir, address(over))) {
            verify(client, s.at(), lastAcked);
        }
    }

    private static void verify(List<String> client, String at, long lastAcked) throws Exception {
        long rows = Long.parseLong(run(client, at, "kill", "verify"));
        assertTrue(rows >= lastAcked + 1, rows + " rows, but " + (lastAcked + 1) + " were acknowledged");
    }

    /**
     * Slice 6 plan §1 item 10, a priority transaction in the client's process: it stays open for more than three times
     * the server's deadline, which a normal one misses, and commits. Another client is killed holding its claims, and
     * they are released, on that server.
     */
    static void claims(List<String> server, List<String> client, Path dir, String over) throws Exception {
        try (Server s = Server.start(server, dir.resolve("claims"), address(over),
                "--knowledge.sequencer.deadline=500ms")) {
            assertEquals("DeadlineExceeded", run(client, s.at(), "claims", "1"));
            killAt(client, s.at(), "claims", "hold", line -> line.equals("holding"));
            assertEquals("20", run(client, s.at(), "claims", "2"));
        }
    }

    /**
     * Slice 6 plan §1 items 8 to 10, an embedder in the client's process: logged in as a role that may write vectors and
     * not the text, killed midway, and run again to the end. The version it filled becomes the default, and is after a
     * restart.
     */
    static void embeds(List<String> server, List<String> client, Path dir, String over) throws Exception {
        Path at = dir.resolve("embed");
        try (Server s = Server.start(server, at, address(over), "--knowledge.embed.lease=1s")) {
            assertEquals("300", run(client, s.at(), "embed", "1"));
            try (dev.vexelray.knowledge.api.Engine admin = dev.vexelray.knowledge.client.KnowledgeClient.connect(
                    s.at(), dev.vexelray.knowledge.api.security.Credentials.password(ADMIN, PASSWORD.toCharArray()))) {
                var security = admin.security();
                for (var c : List.of(
                        new dev.vexelray.knowledge.api.security.SecurityChange.CreateRole(
                                dev.vexelray.knowledge.api.security.Role.user(EMBEDDER)),
                        new dev.vexelray.knowledge.api.security.SecurityChange.AddGrant(
                                dev.vexelray.knowledge.api.security.Grant.on(EMBEDDER,
                                        dev.vexelray.knowledge.api.security.Action.EMBED, "page")),
                        new dev.vexelray.knowledge.api.security.SecurityChange.AddGrant(
                                dev.vexelray.knowledge.api.security.Grant.on(EMBEDDER,
                                        dev.vexelray.knowledge.api.security.Action.SELECT, "page", "text")))) {
                    assertTrue(security.change(c).committed());
                }
                String token = security.createToken(EMBEDDER, 3_600_000_000L);
                killAt(byToken(client, token, s.at(), "embed", "fill"),
                        line -> line.startsWith("landed ") && Integer.parseInt(line.substring(7)) >= 100);
                var c = admin.coverage("page@v2");
                assertTrue(c.pending() > 0 && c.pending() <= 200, () -> "not killed midway: " + c);
                assertEquals("denied", run(byToken(client, token, s.at(), "embed", "fill"), s.at(), "embed", "fill"));
            }
            assertEquals("300", run(client, s.at(), "embed", "2"));
        }
        try (Server s = Server.start(server, at, address(over))) {
            assertEquals("300", run(client, s.at(), "embed", "3"));
        }
    }

    /** Both, with the engine embedded in the client's process, where nothing is killed. */
    static void claimsAndEmbedsEmbedded(List<String> client, Path dir) throws Exception {
        String claims = "embedded:" + dir.resolve("claims");
        assertEquals("Committed", run(client, claims, "claims", "1"));       // the deadline is 10 s there
        assertEquals("20", run(client, claims, "claims", "2"));
        String embed = "embedded:" + dir.resolve("embed");
        assertEquals("300", run(client, embed, "embed", "1"));
        assertEquals("allowed", run(client, embed, "embed", "fill"));       // the owner may write it
        assertEquals("300", run(client, embed, "embed", "2"));
        assertEquals("300", run(client, embed, "embed", "3"));
    }

    private static ProcessBuilder byToken(List<String> client, String token, String... args) {
        List<String> command = new ArrayList<>(client);
        command.addAll(List.of(args));
        ProcessBuilder b = new ProcessBuilder(command).redirectErrorStream(true);
        b.environment().put(ClientWorkload.TOKEN, token);
        return b;
    }

    private static void killAt(List<String> client, String at, String part, String phase,
                               java.util.function.Predicate<String> when) throws Exception {
        List<String> command = new ArrayList<>(client);
        command.addAll(List.of(at, part, phase));
        killAt(loggingIn(command), when);
    }

    /** Runs a phase until it prints a line that {@code when} answers, and kills it there. */
    private static void killAt(ProcessBuilder b, java.util.function.Predicate<String> when) throws Exception {
        Process p = b.start();
        Kill.Output out = new Kill.Output(p);
        try {
            for (String line; !when.test(line = out.next()); ) {
                assertTrue(!line.startsWith("failed") && !line.startsWith("ok "), out::printed);
            }
        } finally {
            p.destroyForcibly();
            assertTrue(p.waitFor(1, TimeUnit.MINUTES), "the client did not die");
        }
    }

    /** The role an embedder logs in as, by a token. */
    static final String EMBEDDER = "workload_embedder";

    /** The role the client binary logs in as by a token (M6 plan §1 item 9): not the admin, and with no password. */
    static final String BY_TOKEN = "workload_service";

    /**
     * M6 plan §1 item 9: the client binary logs in by a token. The admin, from this JVM, makes a role with no password
     * and a token for it; the binary, given only the token in its environment, runs a part's first phase as that role,
     * which creates and owns its tables (A-22). Neither prints the token.
     */
    static void logsInByToken(List<String> server, List<String> client, Path dir, String over) throws Exception {
        String part = "entities";
        try (Server s = Server.start(server, dir.resolve("token"), address(over))) {
            String token;
            try (dev.vexelray.knowledge.api.Engine admin = dev.vexelray.knowledge.client.KnowledgeClient.connect(
                    s.at(), dev.vexelray.knowledge.api.security.Credentials.password(ADMIN, PASSWORD.toCharArray()))) {
                var security = admin.security();
                assertTrue(security.change(new dev.vexelray.knowledge.api.security.SecurityChange.CreateRole(
                        dev.vexelray.knowledge.api.security.Role.user(BY_TOKEN))).committed());
                token = security.createToken(BY_TOKEN, 3_600_000_000L);
            }
            List<String> command = new ArrayList<>(client);
            command.addAll(List.of(s.at(), part, "1"));
            ProcessBuilder b = new ProcessBuilder(command).redirectErrorStream(true);
            b.environment().put(ClientWorkload.TOKEN, token);
            assertEquals(WorkloadTest.FOUND.get(part).getFirst(), run(b, s.at(), part, "1"));
            String secret = token.substring(token.lastIndexOf('_') + 1);
            assertTrue(!s.output().printed().contains(secret), "the server printed the token");
        }
    }
}
