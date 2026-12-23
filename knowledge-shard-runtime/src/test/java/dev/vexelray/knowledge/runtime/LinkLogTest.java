package dev.vexelray.knowledge.runtime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link LinkLog} makes of links that drop: which are worth a line, and what it says to do. */
final class LinkLogTest {

    static {
        Logging.setLevel("knowledge.sessions", Level.INFO);
    }

    final LinkLog log = new LinkLog(30_000);
    final Logging.Capture capture = Logging.capture();

    @AfterEach
    void close() {
        capture.close();
    }

    List<String> lines() {
        return capture.records().stream().map(Logging.Entry::message).toList();
    }

    @Test
    void linksClosedForBeingIdleAreToldFromABadNetwork() {
        log.back(0, 60_100, 40);
        log.back(100, 60_000, 900);
        assertEquals(List.of(), lines(), "two are no pattern");
        log.back(200, 60_050, 40);
        assertEquals(1, lines().size());
        assertTrue(lines().getFirst().startsWith("3 links dropped"), lines().getFirst());
        assertTrue(lines().getFirst().contains("closes idle links"), lines().getFirst());
        log.back(300, 60_050, 40);
        assertEquals(1, lines().size(), "one a minute");
        log.back(61_000, 10, 40);
        assertEquals(1, lines().size(), "the others are over a minute ago");
        log.back(61_100, 7_000, 40);
        log.back(61_200, 90, 40);
        assertEquals(2, lines().size());
        assertFalse(lines().getLast().contains("closes idle links"), lines().getLast());
        assertTrue(lines().getLast().contains("the network between them"), lines().getLast());
    }

    @Test
    void sessionsThatEndForWantOfAClientAreCounted() {
        log.gone(0, "app", 2, 1);
        assertTrue(lines().getFirst().contains("role app") && lines().getFirst().contains("30000 ms")
                && lines().getFirst().contains("2 transactions, 1 of them priority"), lines().getFirst());
        log.gone(1, "app", 0, 0);
        log.gone(2, "app", 0, 0);
        assertEquals(1, lines().size());
        log.gone(ReplicaLog.EVERY, "app", 1, 0);
        assertTrue(lines().getLast().contains("1 transaction. 2 more ended so"), lines().getLast());
    }
}
