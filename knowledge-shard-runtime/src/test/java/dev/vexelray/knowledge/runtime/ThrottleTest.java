package dev.vexelray.knowledge.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** M6 plan W4: failed logins slow the next answer for the same name, doubling to a ceiling, and a success clears it. */
final class ThrottleTest {

    @Test
    void failuresDoubleTheWaitUpToTheCeilingAndASuccessClearsIt() {
        Throttle t = new Throttle();
        assertEquals(5, t.due("alice", 5), "a name never refused is answered at once");
        t.failed("alice", 0);
        assertEquals(Throttle.FIRST, t.due("alice", 0));
        assertEquals(Throttle.FIRST + 7, t.due("alice", Throttle.FIRST + 7), "no wait once it has passed");
        t.failed("alice", 0);
        assertEquals(2 * Throttle.FIRST, t.due("alice", 0));
        for (int i = 0; i < 40; i++) {
            t.failed("alice", 0);
        }
        assertEquals(Throttle.MOST, t.due("alice", 0), "never more than the ceiling");
        assertEquals(3, t.due("bob", 3), "one name's failures slow no other");
        t.succeeded("alice");
        assertEquals(1, t.due("alice", 1));
    }

    @Test
    void itRemembersABoundedNumberOfNames() {
        Throttle t = new Throttle();
        for (int i = 0; i <= Throttle.NAMES; i++) {
            t.failed("n" + i, 0);
        }
        assertEquals(Throttle.NAMES, t.size());
        assertEquals(0, t.due("n0", 0), "the eldest is forgotten");
    }
}
