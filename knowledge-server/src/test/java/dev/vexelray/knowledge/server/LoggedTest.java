package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ReplicaInfo;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.time.PhysicalClock;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.runtime.Replicator;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.PeerAppended;
import dev.vexelray.knowledge.wire.PeerAskVote;
import dev.vexelray.knowledge.wire.PeerChallenge;
import dev.vexelray.knowledge.wire.PeerHello;
import dev.vexelray.knowledge.wire.PeerPing;
import dev.vexelray.knowledge.wire.PeerPong;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.Peered;
import dev.vexelray.runtime.link.Peers;
import org.junit.jupiter.api.Test;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Item 13 of the slice 7 plan: each case of §6.8 is caused, in three replicas in this JVM, and its line found, with its
 * cause and the setting it names. A replica that may not start is {@link FormTest}'s.
 */
final class LoggedTest {

    static final String LOGGER = "knowledge.replica";

    static {
        Logging.setLevel(LOGGER, Level.INFO);               // of itself the tests' console, and what is captured, has less
    }

    /** Lease 300 ms, a heartbeat each 30 ms, elections after 300 to 600 ms, and slow is 50 ms. */
    static ReplicaSettings quick() {
        return new ReplicaSettings(300_000, 8, 1 << 20, 30, 300, 600, 50);
    }

    /** One that nothing but {@link Replicas3#elect} makes stand. */
    static ReplicaSettings steady() {
        return new ReplicaSettings(300_000, 8, 1 << 20, 30, 20_000, 40_000, 50);
    }

    final Map<Integer, SlowFiles> disks = Map.of(1, new SlowFiles(), 2, new SlowFiles(), 3, new SlowFiles());

    Replicas3 three(ReplicaSettings settings) throws Exception {
        return Replicas3.begun((java.util.function.IntFunction<FileIO>) disks::get,
                n -> ShardSettings.defaults().with(settings));
    }

    /** Waits for a line of {@code level} with every one of {@code parts}. */
    static String line(Logging.Capture log, Level level, long withinMillis, String... parts) throws InterruptedException {
        long until = System.nanoTime() + withinMillis * 1_000_000;
        while (true) {
            for (Logging.Entry e : log.records()) {
                if (e.logger().equals(LOGGER) && e.level() == level
                        && List.of(parts).stream().allMatch(e.message()::contains)) {
                    return e.message();
                }
            }
            if (System.nanoTime() > until) {
                throw new AssertionError("no " + level + " line with " + List.of(parts) + " in:\n" + String.join("\n",
                        log.records().stream().map(e -> e.level() + " " + e.message()).toList()));
            }
            Thread.sleep(5);
        }
    }

    static void none(Logging.Capture log, String part) {
        assertFalse(log.records().stream().anyMatch(e -> e.message().contains(part)), part);
    }

    static final Pattern LEADS = Pattern.compile("replica (\\d) leads in term (\\d+), (\\d+) ms after replica (\\d) was last"
            + " heard: (\\d+) ms until that was noticed, (\\d+) ms to be elected, (\\d+) ms to commit and apply what it"
            + " inherited, (\\d+) ms to wait out the last lease, (\\d+) ms to open\\. .*");

    /** A failover's line adds up, and to the time for which the clients had no answer. */
    @Test
    void aFailoverSaysWhereItsTimeWent() throws Exception {
        try (Replicas3 r = three(quick()).launchAll(); Logging.Capture log = Logging.capture()) {
            r.put("before");
            int was = r.leader(10_000);
            AtomicBoolean over = new AtomicBoolean();
            long[] gap = new long[1];
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread client = Thread.ofPlatform().start(() -> {
                try {
                    long last = System.nanoTime();
                    for (int i = 0; !over.get(); i++) {
                        r.put("item" + i);
                        long now = System.nanoTime();
                        gap[0] = Math.max(gap[0], now - last);
                        last = now;
                    }
                } catch (Throwable e) {
                    failed.set(e);
                }
            });
            Thread.sleep(300);
            r.stop(was);
            String line = line(log, Level.WARN, 10_000, " ms after replica " + was + " was last heard");
            Thread.sleep(300);
            over.set(true);
            client.join();
            assertEquals(null, failed.get());

            Matcher m = LEADS.matcher(line);
            assertTrue(m.matches(), line);
            long total = Long.parseLong(m.group(3));
            long sum = 0;
            for (int i = 5; i <= 9; i++) {
                sum += Long.parseLong(m.group(i));
            }
            assertEquals(total, sum, line);
            long seen = gap[0] / 1_000_000;
            assertTrue(Math.abs(seen - total) <= 150, "the clients waited " + seen + " ms, and it says: " + line);
            assertTrue(line.contains("given up because") && line.contains("Most of it went into")
                    && line.contains("knowledge.replica."), line);
            line(log, Level.INFO, 1_000, "replica " + m.group(1) + " leads in term " + m.group(2) + "; this one, "
                    + (6 - was - Integer.parseInt(m.group(1))));
        }
    }

    /** Disks slow on this side, on the other, and the link between them: each is named. */
    @Test
    void aSlowMajorityNamesWhatIsSlow() throws Exception {
        try (Replicas3 r = three(steady()).launchAll()) {
            r.elect(1, 10_000);
            r.put("quick");
            try (Logging.Capture log = Logging.capture()) {
                disks.get(1).forceMillis = 120;
                r.put("own");
                line(log, Level.WARN, 6_000, "knowledge.replica.slow", "this replica's own disk came last",
                        "Its disk is slow");
                disks.get(1).forceMillis = 0;
            }
            // Past the 10 s in which a line of a kind is held, this one says which other replica, and what of it.
            disks.get(2).forceMillis = 150;
            disks.get(3).forceMillis = 150;
            try (Logging.Capture log = Logging.capture()) {
                long until = System.nanoTime() + 14_000_000_000L;
                while (System.nanoTime() < until && log.records().stream().noneMatch(e -> e.message()
                        .contains("That replica's disk is slow"))) {
                    r.put("others");
                }
                String line = line(log, Level.WARN, 1_000, "completed it", "That replica's disk is slow");
                assertTrue(line.contains("replica 2 completed it") || line.contains("replica 3 completed it"), line);
                // And a read that had to wait for a renewal says so, once the lease is shorter than the majority takes.
                disks.get(2).forceMillis = 450;
                disks.get(3).forceMillis = 450;
                until = System.nanoTime() + 10_000_000_000L;
                while (System.nanoTime() < until && log.records().stream().noneMatch(e -> e.message()
                        .contains("a read waited"))) {
                    Thread.sleep(400);                  // nobody reads, so the lease runs out
                    r.items(1);
                }
                line(log, Level.WARN, 1_000, "a read waited", "for the lease", "knowledge.replica.lease");
            } finally {
                disks.values().forEach(d -> d.forceMillis = 0);
            }
        }
    }

    static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    @Test
    void aSlowLinkIsToldFromASlowDisk() throws Exception {
        int[] ports = {0, freePort(), freePort(), freePort()};
        // Replica 3 leads; both the others are reached by way of a relay each.
        try (Relay to1 = new Relay(ports[1]); Relay to2 = new Relay(ports[2])) {
            Replicas3 r = three(steady());
            r.listens = n -> "tcp:127.0.0.1:" + ports[n];
            r.ways = (n, m) -> n == 3 ? (m == 1 ? to1 : to2).address() : "tcp:127.0.0.1:" + ports[m];
            try (r; Logging.Capture log = Logging.capture()) {
                r.launchAll();
                r.elect(3, 10_000);
                r.put("quick");
                to1.wayMillis = 60;
                to2.wayMillis = 60;
                Thread.sleep(1_500);                        // the pings meet it too
                r.put("slow");
                line(log, Level.WARN, 6_000, "completed it", "The link to it is slow");
            }
        }
    }

    /** One replica's disk stalls for some seconds; one is stopped and comes back; then two are gone. */
    @Test
    void aReplicaThatIsBehindOrMissingAndNoMajority() throws Exception {
        try (Replicas3 r = three(quick()); Logging.Capture log = Logging.capture()) {
            r.launchAll();
            r.put("first");
            int leader = r.leader(10_000);
            int slow = leader == 1 ? 2 : 1;
            int other = 6 - leader - slow;
            disks.get(slow).forceMillis = 60_000;
            long until = System.nanoTime() + 9_000_000_000L;
            while (System.nanoTime() < until && log.records().stream().noneMatch(e -> e.message().contains("behind, and"))) {
                r.put("more");
            }
            line(log, Level.WARN, 1_000, "replica " + slow + " is ", "falls further behind",
                    "though its link is up: it waits for its disk");
            disks.get(slow).forceMillis = 0;
            line(log, Level.INFO, 5_000, "replica " + slow + " has caught up");

            leader = r.leader(5_000);
            int gone = leader == other ? slow : other;
            r.stop(gone);
            line(log, Level.WARN, 13_000, "replica " + gone + " has not been heard for 1",
                    "If one more is lost, nothing is read or written", "knowledge.replica.keep", "--replicas=show");
            List<ReplicaInfo> list = r.engine(leader).replicas().list();
            assertEquals(List.of(1, 2, 3), list.stream().map(ReplicaInfo::number).toList());
            assertTrue(list.get(leader - 1).leads() && !list.get(gone - 1).leads(), list.toString());
            assertTrue(list.get(gone - 1).silent() > 9_000, list.toString());
            r.launch(gone);
            line(log, Level.INFO, 5_000, "replica " + gone + " is back");

            none(log, "no replica has led");
            r.stop(leader);
            r.stop(gone);
            line(log, Level.ERROR, 5_000, "no replica has led for", "nothing is read or written", "It takes 2 of the 3",
                    "Not heard: replica " + Math.min(leader, gone) + " for ",
                    "replica " + Math.max(leader, gone) + " for ", "Start them", "--accept-loss", "--replicas=show");
            r.launch(gone);
            line(log, Level.INFO, 5_000, "there is a leader again");
        }
    }

    @Test
    void manyElectionsAndClocksApart() throws Exception {
        PhysicalClock ahead = () -> PhysicalClock.system().nowMicros() + 400_000;
        Replicas3 r = Replicas3.begun(disks::get, n -> {
            ShardSettings s = ShardSettings.defaults().with(steady());
            return n == 3 ? s.with(ahead) : s;
        });
        try (r; Logging.Capture log = Logging.capture()) {
            r.launchAll();
            r.elect(1, 10_000);
            line(log, Level.WARN, 5_000, "replica 3's clock is ", "ahead of this one's", "over half of knowledge.maxOffset",
                    "time synchronisation");
            r.elect(2, 10_000);
            r.elect(1, 10_000);
            String line = line(log, Level.WARN, 5_000, "elections in a minute", "replica 1 for term", "replica 2 for term");
            assertTrue(line.contains("stood still"), line);
        }
    }

    /** Nobody is heard at the replicas' end without the key, and no client by any means. */
    @Test
    void whoIsNoReplicaIsNotHeard() throws Exception {
        java.nio.file.Path wrong = Replicas3.key("another key than the one they share");
        Replicas3 r = three(quick());
        r.keys = n -> n == 3 ? wrong : Replicas3.KEY;
        try (r; Logging.Capture log = Logging.capture()) {
            r.launchAll();
            r.put("by two");
            line(log, Level.ERROR, 5_000, "calls itself replica", "does not have this one's key",
                    "knowledge.replica.key.file");
            int leader = r.leader(5_000);
            assertTrue(leader != 3);
            assertTrue(r.shard(3).replication().last() < r.shard(leader).replication().last(), "it was told nothing");

            // A client that comes to the replicas' end by mistake is told so, and not served.
            assertThrows(RuntimeException.class, () -> KnowledgeClient.connect(r.address(leader)).close());
            assertTrue(log.records().stream().anyMatch(e -> e.message().contains("client connects to an end named clients,"
                    + " and this one is peers")), log.records().toString());
        }
    }

    /** Whoever does not keep to that: every end carries every message, so each handler asks which one it came by. */
    @Test
    void whatComesByTheWrongEndIsNotHeard() throws Exception {
        try (Replicas3 r = three(steady()).launchAll()) {
            r.elect(1, 10_000);
            r.put("one");
            Replicas3.Running to = r.running.get(1);
            long term = r.shard(1).replication().term();
            // As a client, and as somebody at the replicas' end who has shown no key.
            for (Peer by : List.of(new Peer("clients", 7, "client"), new Peer(Replicator.PEERS, 77, "suite-shard"))) {
                to.host().publish(Peers.from(by.end(), PeerAskVote.TOPIC), new Peered<>(by,
                        new PeerAskVote(1, 2, 1, term + 1_000, false, 1L << 40, term + 999)));
                to.host().publish(Peers.from(by.end(), PeerAppended.TOPIC), new Peered<>(by,
                        new PeerAppended(2, 2, 1, term + 1_000, true, 0, 1L << 40)));
                to.host().publish(Peers.from(by.end(), PeerPing.TOPIC), new Peered<>(by, new PeerPing(3, 1)));
            }
            // A client is not even asked for the key: the replicas' handshake is begun at their own end only.
            Peer client = new Peer("clients", 8, "client");
            to.host().publish(Peers.from("clients", PeerHello.TOPIC), new Peered<>(client,
                    new PeerHello(4, 1, 2, 2, new byte[32])));
            // And a client's request at the replicas' end.
            Peer stranger = new Peer(Replicator.PEERS, 78, "client");
            to.host().publish(Peers.from(Replicator.PEERS, Ids.TOPIC), new Peered<>(stranger, new Ids(5, 1_000, "item", 1)));
            Refused refused = to.host().await(Peers.to(Replicator.PEERS, Refused.TOPIC),
                    m -> ((Peered<?>) m).peer().equals(stranger), Duration.ofSeconds(5)).message();
            assertTrue(refused.toString().contains("is for replicas"), refused.toString());
            // Nor is a client served by a replica that follows, should one come as its port closes: it is told so.
            dev.vexelray.runtime.link.Runtimes.Running second = r.running.get(2).host();
            Peer late = new Peer("clients", 9, "client");
            second.publish(Peers.from("clients", Hello.TOPIC), new Peered<>(late,
                    new Hello(6, 1_000, "OWNER", "", new byte[0])));
            Refused follows = second.await(Peers.to("clients", Refused.TOPIC),
                    m -> ((Peered<?>) m).peer().equals(late), Duration.ofSeconds(5)).message();
            assertEquals(Specs.NOT_LEADER, follows.kind());
            assertTrue(follows.message().contains("does not lead the shard"), follows.message());
            KnowledgeClient.connect("local:" + r.name + "-clients-1").close();
            r.put("two");
            assertEquals(term, r.shard(1).replication().term(), "the forged messages were not heard");
            assertTrue(r.shard(1).leads());
            assertEquals(List.of(), to.host().heard(Peers.to("clients", PeerPong.TOPIC)));
            assertEquals(List.of(), to.host().heard(Peers.to("clients", PeerChallenge.TOPIC)));
        }
    }
}
