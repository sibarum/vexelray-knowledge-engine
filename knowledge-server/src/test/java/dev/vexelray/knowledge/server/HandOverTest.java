package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.RunOptions;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.runtime.link.Listen;
import dev.vexelray.runtime.link.Peers;
import org.junit.jupiter.api.Test;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The port that only the leader opens, clients that are given every replica's, and the lead handed over (slice 7 plan
 * W7), on three replicas in this JVM. {@link FailoverTest} does it with processes that are killed.
 */
final class HandOverTest {

    private final Map<Integer, FileIO> disks = Map.of(1, new FaultyFileIO(), 2, new FaultyFileIO(), 3, new FaultyFileIO());

    private Replicas3 three(ReplicaSettings settings) throws Exception {
        return Replicas3.begun(disks::get, n -> ShardSettings.defaults().with(settings));
    }

    private static int up(ClientEngine e, Id counter) {
        return e.run(RunOptions.snapshot(), t -> RunTest.up(t, counter));
    }

    /** A client goes on by itself at each new leader, and every count it was told of is there once. */
    @Test
    void theLeadIsHandedOverAndClientsGoWithIt() throws Exception {
        try (Replicas3 r = three(LoggedTest.steady()).launchAll()) {
            r.elect(1, 10_000);
            try (ClientEngine e = KnowledgeClient.connect(r.clients())) {
                Id counter = RunTest.counter(e);
                int[] order = {2, 3, 0};
                for (int to : order) {
                    int from = r.leader(10_000);
                    int counted = up(e, counter);
                    int next = e.replicas().handOver(to);
                    assertTrue(next != from && (to == 0 || next == to), from + " to " + to + ": " + next);
                    long began = System.nanoTime();
                    assertEquals(counted + 1, up(e, counter));
                    System.out.println("[hand over] from " + from + " to " + next + ": the next commit "
                            + (System.nanoTime() - began) / 1_000_000 + " ms after");
                    assertEquals(next, r.leader(1_000));
                }
                List<SecurityEvent> audit = e.security().audit(Timestamp.ZERO, Timestamp.MAX).stream()
                        .filter(a -> a.event().equals(SecurityEvent.LEAD_HANDED_OVER)).toList();
                assertEquals(3, audit.size(), audit.toString());
                assertTrue(audit.getFirst().detail().startsWith("from replica 1, in term ")
                        && audit.getFirst().detail().endsWith(", to replica 2"), audit.toString());
                assertEquals(Role.OWNER, audit.getFirst().role());
            }
        }
    }

    /** What cannot be done changes nothing, and says why. */
    @Test
    void aReplicaThatCannotLeadIsNotHandedTo() throws Exception {
        try (Replicas3 r = three(LoggedTest.quick()).launchAll();
             ClientEngine e = KnowledgeClient.connect(r.clients())) {
            int leader = r.leader(10_000);
            long term = r.shard(leader).replication().term();
            assertRefused(e, leader, "replica " + leader + " has it");
            assertRefused(e, 9, "there is no replica 9");
            int gone = leader % 3 + 1;
            r.stop(gone);
            Thread.sleep(400);          // longer than its election time: by then it may be gone
            assertRefused(e, gone, "replica " + gone + " has not answered for ");
            assertTrue(e.security().change(new SecurityChange.CreateRole(Role.user("ann"))).committed());
            assertThrows(AccessDenied.class, () -> r.engine(leader).as("ann").replicas().handOver(0));
            assertEquals(term, r.shard(leader).replication().term());
            assertTrue(e.security().audit(Timestamp.ZERO, Timestamp.MAX).stream()
                    .noneMatch(a -> a.event().equals(SecurityEvent.LEAD_HANDED_OVER)));
        }
    }

    private static void assertRefused(ClientEngine e, int to, String why) {
        EngineException x = assertThrows(EngineException.class, () -> e.replicas().handOver(to));
        assertTrue(x.getMessage().contains(why), x.getMessage());
    }

    /**
     * A client that comes just as a replica ceases to lead, before its port is closed, is refused for that, and not for
     * good: it goes to the next once the port is closed.
     */
    @Test
    void aLoginAtOneThatHasCeasedToLeadIsNotRefusedForGood() throws Exception {
        try (Replicas3 r = three(LoggedTest.steady()).launchAll()) {
            r.elect(1, 10_000);
            var second = r.running.get(2).host();
            second.publish(Listen.TOPIC, new Listen("clients", true));
            AtomicReference<ClientEngine> engine = new AtomicReference<>();
            Thread connecting = Thread.ofPlatform().start(() -> engine.set(KnowledgeClient.connect(
                    "local:" + r.name + "-clients-2,local:" + r.name + "-clients-1")));
            second.await(Peers.to("clients", Refused.TOPIC), 2, Duration.ofSeconds(10));
            second.publish(Listen.TOPIC, new Listen("clients", false));
            connecting.join(20_000);
            try (ClientEngine e = engine.get()) {
                assertEquals(3, e.replicas().list().size());
            }
        }
    }

    /** A call that waits for a leader says so, and where one is looked for; it goes on when there is one. */
    @Test
    void aCallThatWaitsLongForALeaderSaysSo() throws Exception {
        Logging.setLevel("knowledge.client", Level.INFO);      // of itself what is captured has less
        try (Replicas3 r = three(LoggedTest.quick()).launchAll();
             ClientEngine e = KnowledgeClient.connect(r.clients());
             Logging.Capture log = Logging.capture()) {
            Id counter = RunTest.counter(e);
            int leader = r.leader(10_000);
            r.stop(leader % 3 + 1);
            r.stop((leader + 1) % 3 + 1);           // the last one leads no more once it hears of no other
            Thread up = Thread.ofPlatform().start(() -> up(e, counter));
            long until = System.nanoTime() + 20_000_000_000L;
            while (log.records().stream().noneMatch(x -> x.level() == Level.WARN
                    && x.logger().equals("knowledge.client") && x.message().contains("1 call waits for a server")
                    && x.message().contains("-clients-1 or local:" + r.name + "-clients-2 or local:"))) {
                assertTrue(System.nanoTime() < until, () -> log.records().toString());
                Thread.sleep(20);
            }
            assertTrue(r.launch(leader % 3 + 1).started());
            up.join(20_000);
            assertTrue(!up.isAlive(), "the call went on once a replica led");
            assertTrue(log.records().stream().anyMatch(x -> x.message().startsWith("logged in again, ")));
            assertEquals(2, up(e, counter));
        }
    }
}
