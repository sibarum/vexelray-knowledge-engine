package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.client.ClientEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ProxyTest} with a proxy that people run, by hand (slice 7 plan §1 item 11), and with the configuration that the
 * docs give for it, {@code docs/proxy}, but for the addresses. {@code -Dknowledge.proxy} is
 * {@code nginx} or {@code haproxy}, and {@code -Dknowledge.proxy.program} its program; without them nothing runs.
 */
@EnabledIfSystemProperty(named = "knowledge.proxy", matches = "nginx|haproxy")
final class RealProxyTest {

    private static final String KIND = System.getProperty("knowledge.proxy", "");

    @TempDir
    Path dir;

    /** The proxy's process, in front of {@code servers}, at {@code port}. */
    private Process proxy(Servers3 servers, int port) throws Exception {
        String file = KIND.equals("nginx") ? "nginx.conf" : "haproxy.cfg";
        String conf = Files.readString(Path.of("..", "docs", "proxy", file));
        int n = 0;
        for (String host : List.of("a", "b", "c")) {
            String at = servers.address(++n).substring("tcp:".length());
            assertTrue(conf.contains(" " + host + ":7400"), "the docs' " + file + " names " + host);
            conf = conf.replace(" " + host + ":7400", " " + at);
        }
        conf = conf.replace("listen 7400;", "listen 127.0.0.1:" + port + ";").replace("bind :7400",
                "bind 127.0.0.1:" + port);
        assertTrue(!conf.contains(":7400") && conf.contains("127.0.0.1:" + port), conf);
        Path home = Files.createDirectories(dir.resolve("proxy"));
        Files.createDirectories(home.resolve("logs"));
        Files.createDirectories(home.resolve("temp"));
        Path at = Files.writeString(home.resolve(file), conf);
        String program = System.getProperty("knowledge.proxy.program");
        // Neither goes to the background: nginx as one process, so that ending it ends it all.
        List<String> command = KIND.equals("nginx")
                ? List.of(program, "-p", home + "/", "-c", at.toString(), "-g", "daemon off; master_process off;")
                : List.of(program, "-db", "-f", at.toString().replace('\\', '/'));
        Process p = new ProcessBuilder(command).directory(home.toFile()).redirectErrorStream(true)
                .redirectOutput(home.resolve("out.log").toFile()).start();
        if (p.waitFor(1, TimeUnit.SECONDS)) {
            throw new AssertionError(KIND + " ended: " + Files.readString(home.resolve("out.log")));
        }
        return p;
    }

    private void behind(Behind work) throws Exception {
        int port = ClientHost.freePort();
        try (Servers3 servers = new Servers3(dir)) {
            Process p = proxy(servers, port);
            try {
                work.run(servers, "tcp:127.0.0.1:" + port);
            } finally {
                p.destroyForcibly().waitFor();
            }
        }
    }

    private interface Behind {
        void run(Servers3 servers, String address) throws Exception;
    }

    @Test
    void theLeaderIsKilledBehindIt() throws Exception {
        int kills = Integer.getInteger("knowledge.failover.kills", 10);
        long[] took = new long[kills];
        behind((servers, address) -> FailoverTest.with(servers, address, "killed " + kills + " times behind " + KIND,
                (s, e, counter) -> {
                    for (int i = 0; i < kills; i++) {
                        s.whole(e);
                        int leader = Servers3.leader(e);
                        long from = System.nanoTime();
                        s.kill(leader);
                        FailoverTest.probe(e);
                        took[i] = FailoverTest.millis(from, System.nanoTime());
                        s.launch(leader);
                    }
                }));
        System.out.println("[" + KIND + "] writes accepted again after, in ms: " + Arrays.toString(took));
        assertTrue(Arrays.stream(took).max().orElseThrow() < FailoverTest.WITHIN_MILLIS, Arrays.toString(took));
    }

    /**
     * Its port still takes connections, which the system does for it until some dozens wait. So a check that only connects
     * takes it for well at first, and a new connection may be sent there; its client gives that one up after 5 s.
     */
    @Test
    void theLeaderStandsStillBehindIt() throws Exception {
        behind((servers, address) -> FailoverTest.with(servers, address, "paused behind " + KIND, (s, e, counter) -> {
            s.whole(e);
            int leader = Servers3.leader(e);
            long from = System.nanoTime();
            s.pause(leader, true);
            try (ClientEngine fresh = FailoverTest.connect(address)) {
                FailoverTest.probe(fresh);
                System.out.println("[" + KIND + "] stands still: a new client writes after "
                        + FailoverTest.millis(from, System.nanoTime()) + " ms");
                FailoverTest.probe(e);
                System.out.println("[" + KIND + "] stands still: one that was there writes after "
                        + FailoverTest.millis(from, System.nanoTime()) + " ms");
            } finally {
                s.pause(leader, false);
            }
        }));
    }

    /** What both ends say every 10 s keeps a link open for longer than the proxy leaves one idle. */
    @Test
    void anIdleLinkStaysOpen() throws Exception {
        behind((servers, address) -> {
            try (ClientEngine e = FailoverTest.connect(address)) {
                assertTrue(e.ddl(Ddl.createTable(FailoverTest.PROBE)).committed());
                Thread.sleep(75_000);
                FailoverTest.probe(e);
                assertEquals(0, e.link().resumed() + e.link().session());
            }
        });
    }
}
