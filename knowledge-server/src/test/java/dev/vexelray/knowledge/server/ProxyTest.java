package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behind a proxy (slice 7 plan §1 item 11): every client is given one address, a {@link Proxy}'s, which knows only
 * whether each server's port accepts connections. {@link FailoverTest} is the same with clients that know every server.
 */
final class ProxyTest {

    /** How often it checks each port. What it takes to notice a new leader adds to a failover. */
    static final long EVERY_MILLIS = 500;

    @TempDir
    Path dir;

    /** Item 4 through a proxy: one that checks, and every other time one that tries. */
    @Test
    void theLeaderIsKilledBehindIt() throws Exception {
        int kills = Integer.getInteger("knowledge.failover.kills", 10);
        long[] took = new long[kills];
        try (Servers3 servers = new Servers3(dir); Proxy proxy = servers.proxy(EVERY_MILLIS)) {
            FailoverTest.with(servers, proxy.address(), "killed " + kills + " times behind a proxy", (s, e, counter) -> {
                for (int i = 0; i < kills; i++) {
                    s.whole(e);
                    int leader = Servers3.leader(e);
                    proxy.checking = i % 2 == 0;
                    long from = System.nanoTime();
                    s.kill(leader);
                    FailoverTest.probe(e);
                    took[i] = FailoverTest.millis(from, System.nanoTime());
                    s.launch(leader);
                }
            });
            System.out.println("[proxy] writes accepted again after, in ms, checking and trying in turn: "
                    + Arrays.toString(took) + ", " + proxy.checks() + " checks");
            assertTrue(Arrays.stream(took).max().orElseThrow() < FailoverTest.WITHIN_MILLIS, Arrays.toString(took));
        }
    }

    /**
     * It drops links at random, the leader is killed and handed from meanwhile, and at last it carries nothing on any
     * link there is and tells nobody, which takes both ends 30 s to notice. Nothing is lost or done twice.
     */
    @Test
    void itDropsAndStalls() throws Exception {
        long seed = Long.getLong("knowledge.cuts.seed", System.nanoTime());
        Random random = new Random(seed);
        try (Servers3 servers = new Servers3(dir); Proxy proxy = servers.proxy(EVERY_MILLIS)) {
            FailoverTest.with(servers, proxy.address(), "behind a proxy that drops, seed " + seed, (s, e, counter) -> {
                s.whole(e);
                drop(proxy, random, 20);
                long resumed = e.link().resumed();
                assertTrue(resumed >= 10 && e.link().session() == 0, resumed + " times back in one session");
                int leader = Servers3.leader(e);
                s.kill(leader);
                drop(proxy, random, 20);
                FailoverTest.probe(e);
                s.launch(leader);
                s.whole(e);
                int next = e.replicas().handOver(leader);
                assertEquals(leader, next);
                drop(proxy, random, 20);
                FailoverTest.probe(e);
                assertEquals(leader, Servers3.leader(e));

                long before = e.link().resumed();
                long from = System.nanoTime();
                proxy.relay.stall();
                while (e.link().resumed() == before) {
                    assertTrue(FailoverTest.millis(from, System.nanoTime()) < 35_000, "not back after a stall");
                    Thread.sleep(20);
                }
                System.out.println("[proxy] " + before + " links dropped and resumed; back from a silent one after "
                        + FailoverTest.millis(from, System.nanoTime()) + " ms");
            });
        }
    }

    private static void drop(Proxy proxy, Random random, int times) throws InterruptedException {
        for (int i = 0; i < times; i++) {
            Thread.sleep(random.nextInt(50, 400));
            proxy.relay.cut();
        }
    }

    /**
     * One that closes idle links after less than the 10 s after which both ends say something costs a session nothing
     * but pauses, and the server's log says what it is; one that allows more never closes any. With no server to send
     * it to, a client's connection is accepted and closed, and its log says that nobody answers.
     */
    @Test
    void itClosesIdleLinks() throws Exception {
        Logging.setLevel("knowledge.client", Level.INFO);
        int port = ClientHost.freePort();
        try (Relay hasty = new Relay(port); Relay patient = new Relay(port); Logging.Capture log = Logging.capture()) {
            hasty.idleMillis = 6_000;
            patient.idleMillis = 12_000;
            ClientHost.Linked l = ClientHost.open(new FaultyFileIO(), ShardSettings.defaults(), "tcp:127.0.0.1:" + port,
                    hasty.address());
            try (ClientEngine e = l.engine();
                 ClientEngine other = KnowledgeClient.connect(patient.address(), ClientHost.credentials("tcp:"))) {
                assertTrue(e.ddl(Ddl.createTable(ResumeTest.ITEM)).committed());
                PriorityLinkTest.until(() -> says(log, "knowledge.sessions", "3 links dropped and their sessions came back",
                        "closes idle links after that time", "Let it allow more than 10 s"), "the server says what it is");
                Thread.sleep(5_000);
                assertTrue(hasty.accepted() >= 4 && e.link().session() == 0, hasty.accepted() + " links");
                assertEquals(1, patient.accepted(), "one link throughout");
                assertEquals(0, other.link().resumed());

                hasty.refusing = true;
                hasty.cut();
                CompletableFuture<Void> put = CompletableFuture.runAsync(() -> assertTrue(PriorityLinkTest.alone(e,
                        t -> t.insert("item", Row.of(1))).committed()));
                PriorityLinkTest.until(() -> says(log, "knowledge.client", "1 call waits for a server",
                        "none has answered for ", "a proxy in front of them"), "the client says that nobody answers");
                hasty.refusing = false;
                put.get(20, TimeUnit.SECONDS);
                assertEquals(1, PriorityLinkTest.count(other));
            }
        }
    }

    private static boolean says(Logging.Capture log, String logger, String... parts) {
        return List.copyOf(log.records()).stream().anyMatch(r -> r.level() == Level.WARN && r.logger().equals(logger)
                && Arrays.stream(parts).allMatch(r.message()::contains));
    }
}
