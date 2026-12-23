package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.ReplicaEvent;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.Replication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link ReplicaLog} makes of facts that three replicas in one JVM cannot be brought to: pauses, and long times. */
final class ReplicaLogTest {

    static {
        Logging.setLevel(ReplicaLog.NAME, Level.INFO);
    }

    final Map<Integer, ReplicaLog.Other> others = new HashMap<>(Map.of(2, new ReplicaLog.Other(2, 0),
            3, new ReplicaLog.Other(3, 0)));
    final ReplicaLog log = new ReplicaLog(1, 3, new ReplicaSettings(1_000_000, 8, 1_000_000, 100, 1_000, 2_000), 500_000,
            others);
    final Logging.Capture capture = Logging.capture();

    @AfterEach
    void close() {
        capture.close();
    }

    List<String> lines() {
        return capture.records().stream().map(Logging.Entry::message).toList();
    }

    String last() {
        return lines().getLast();
    }

    static Replication leading(long last, long two, long three) {
        return new Replication(1, List.of(1, 2, 3), true, true, 5, 1, last, last,
                List.of(new Replication.Follower(2, two, 0, false), new Replication.Follower(3, three, 0, false)));
    }

    static Replication following(int leader) {
        return new Replication(1, List.of(1, 2, 3), false, false, 5, leader, 100, 100, List.of());
    }

    void hear(long now, int... replicas) {
        for (int n : replicas) {
            others.get(n).linked = true;
            others.get(n).heardAt = now;
        }
    }

    @Test
    void anElectionAfterAPauseIsBlamedOnThePause() {
        for (int i = 0; i < 3; i++) {
            log.event(new ReplicaEvent.Stood(2, 6 + i, 1_100), 1_000 * i);
        }
        assertTrue(last().startsWith("3 elections in a minute: replica 2 for term 6"), last());
        assertTrue(last().contains("No replica says that it stood still"), last());
        log.paused(100, 3_000);
        assertEquals(0, log.paused(3_000), "a moment is not worth telling");
        log.paused(1_700, 3_000);
        assertTrue(last().contains("stood still for 1700 ms") && last().contains("knowledge.replica.election"), last());
        others.get(3).answered(3_100, 500, 0, 0, 0, 2_400);
        // Another within 10 s is held; what is said then is the newest, and how many there were.
        int said = lines().size();
        log.event(new ReplicaEvent.Stood(2, 9, 1_100), 3_200);
        log.event(new ReplicaEvent.Stood(2, 10, 1_100), 4_000);
        assertEquals(said, lines().size());
        log.tick(following(2), i -> 0, 13_000);
        assertEquals(said + 1, lines().size());
        assertTrue(last().startsWith("5 elections in a minute") && last().contains("This replica stood still for 1700 ms")
                && last().contains("Replica 3 stood still for 2400 ms") && last().contains("knowledge.replica.election")
                && last().endsWith("(1 more like it in 10 s)"), last());
        log.event(new ReplicaEvent.Stood(2, 11, 1_100), 90_000);
        assertEquals(said + 1, lines().size(), "the others are more than a minute ago");
        assertEquals(0, log.paused(90_000), "and so is the pause");
    }

    @Test
    void theLeaderThatPausedSaysSoAsItStops() {
        log.paused(3_000, 1_000);
        log.event(new ReplicaEvent.Stopped(5, "it heard no majority"), 1_010);
        assertTrue(last().contains("it heard no majority. It had stood still for 3000 ms"), last());
    }

    @Test
    void oneThatGainsIsToldFromOneThatDoesNotAndACopyIsAnnounced() {
        for (int s = 0; s <= 8; s++) {
            hear(s * 1_000L, 2, 3);
            log.tick(leading(100 * s, 100 * s, 0), from -> from <= 1 ? 200_000 : 0, s * 1_000L);
        }
        String behind = lines().stream().filter(l -> l.startsWith("replica 3 is ")).findFirst().orElseThrow();
        assertTrue(behind.contains("falls further behind") && !behind.contains("a copy of the segments"), behind);
        assertFalse(lines().stream().anyMatch(l -> l.startsWith("replica 2 is ")), "the other is level");
        // It gains 20 records a second. Lines of a kind are 10 s apart, so the third is due at 26 s.
        for (int s = 9; s <= 27; s++) {
            hear(s * 1_000L, 2, 3);
            log.tick(leading(100 * s, 100 * s, 120 * (s - 9)), from -> 600_000, s * 1_000L);
        }
        assertTrue(last().startsWith("replica 3 is ") && last().contains("is gaining")
                && last().contains("a copy of the segments"), last());
        hear(28_000, 2, 3);
        log.tick(leading(2_800, 2_800, 2_800), from -> 0, 28_000);
        assertEquals("replica 3 has caught up", last());
        hear(40_000, 2, 3);
        log.tick(leading(2_800, 2_800, 2_800), from -> 0, 40_000);
        assertEquals("replica 3 has caught up", last(), "what was held of its being behind is no longer so");
    }

    @Test
    void withoutALeaderItSaysSoLessAndLessOften() {
        hear(0, 2);
        int said = 0;
        for (int s = 0; s <= 600; s++) {
            hear(s * 1_000L, 2);
            log.tick(following(0), i -> 0, s * 1_000L);
            if (s == 3) {
                assertEquals(List.of(), lines(), "an election takes a moment");
            }
        }
        List<String> none = lines().stream().filter(l -> l.startsWith("no replica has led")).toList();
        assertTrue(none.size() >= 10 && none.size() <= 13, none.size() + " in ten minutes");
        assertTrue(none.getLast().contains("which are enough, and none was elected yet"), none.getLast());
        log.tick(following(2), i -> 0, 601_000);
        assertEquals("there is a leader again, replica 2, after 10 min without", last());
    }

    @Test
    void aFailoverNamesItsLargestPartsSetting() {
        log.event(new ReplicaEvent.Leads(6, 2, "it heard no leader", 1_500, 20, 10, 700, 5), 0);
        assertTrue(last().startsWith("replica 1 leads in term 6, 2235 ms after replica 2 was last heard"), last());
        assertTrue(last().contains("Most of it went into noticing: a shorter knowledge.replica.election than 1000 ms"),
                last());
        log.event(new ReplicaEvent.Leads(7, 2, "it heard no leader", 500, 20, 10, 1_400, 5), 0);
        assertTrue(last().contains("knowledge.replica.lease (1000 ms) and knowledge.maxOffset (500 ms)"), last());
        log.event(new ReplicaEvent.Leads(8, 2, "it heard no leader", 500, 20, 4_000, 700, 5), 0);
        assertTrue(last().contains("applying: a disk was slow"), last());
        log.event(new ReplicaEvent.Leads(9, 2, "replica 2 hands over to it", 1, 5, 2, 0, 3), 0);
        assertFalse(last().contains("Most of it"), "a handover needs no advice: " + last());
    }
}
