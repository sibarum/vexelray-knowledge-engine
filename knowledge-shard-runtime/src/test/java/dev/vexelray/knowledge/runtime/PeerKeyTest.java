package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.storage.store.Replicas;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the replicas show each other (slice 7 plan N-14), and which stores may start as one. */
final class PeerKeyTest {

    static final UUID FORMING = new UUID(1, 2);
    static final String TEXT = "0123456789abcdef0123456789abcdef";

    static byte[] nonce(int fill) {
        byte[] n = new byte[PeerKey.NONCE];
        Arrays.fill(n, (byte) fill);
        return n;
    }

    @Test
    void aProofIsGoodForItsLinkItsSideAndItsKeyOnly() {
        PeerKey key = new PeerKey(TEXT + "\n");
        PeerKey.Side a = new PeerKey.Side(FORMING, 2, nonce(1));
        PeerKey.Side b = new PeerKey.Side(FORMING, 1, nonce(2));
        byte[] opened = key.proof(true, a, b);
        assertTrue(new PeerKey(TEXT).proves(opened, true, a, b), "the line's end is no part of it");
        assertFalse(key.proves(opened, false, a, b), "one side's does not serve as the other's");
        assertFalse(key.proves(opened, true, b, a));
        assertFalse(key.proves(opened, true, a, new PeerKey.Side(FORMING, 1, nonce(3))), "nor on another link");
        assertFalse(key.proves(opened, true, new PeerKey.Side(FORMING, 3, nonce(1)), b), "nor for another number");
        assertFalse(key.proves(opened, true, new PeerKey.Side(new UUID(1, 3), 2, nonce(1)), b), "nor another forming");
        assertFalse(new PeerKey(TEXT + "x").proves(opened, true, a, b));
        assertFalse(key.proves(new byte[0], true, a, b));
        assertFalse(key.proves(null, true, a, b), "whatever is sent, it is only refused");
        PeerKey.Side none = new PeerKey.Side(FORMING, 2, null);
        assertFalse(key.proves(key.proof(true, none, b), true, none, b));
        assertTrue(assertThrows(IllegalStateException.class, () -> new PeerKey("short")).getMessage()
                .contains("it needs 32 or more"));
        assertTrue(assertThrows(IllegalStateException.class, () -> PeerKey.read("no/such/file")).getMessage()
                .contains("knowledge.replica.key.file"));
    }

    static String refused(boolean empty, Replicas of, boolean meant, boolean key) {
        return assertThrows(IllegalStateException.class, () -> ReplicaStarter.mayStart(empty, of, meant, key)).getMessage();
    }

    @Test
    void aStoreThatIsNotWhatTheSettingsExpectDoesNotStart() {
        Replicas one = new Replicas(FORMING, List.of(1), 1);
        Replicas three = new Replicas(FORMING, List.of(1, 2, 3), 2);
        Replicas unnamed = new Replicas(FORMING, List.of(1, 2, 3), 0);
        assertDoesNotThrow(() -> ReplicaStarter.mayStart(true, null, false, false));
        assertDoesNotThrow(() -> ReplicaStarter.mayStart(false, null, false, false));
        assertDoesNotThrow(() -> ReplicaStarter.mayStart(false, one, false, false));
        assertDoesNotThrow(() -> ReplicaStarter.mayStart(false, three, true, true));
        for (String why : List.of(refused(true, null, true, true), refused(false, null, true, true),
                refused(false, one, true, true))) {
            assertTrue(why.contains("--replicas=form") && why.contains("--replicas=adopt"), why);
        }
        assertTrue(refused(true, null, true, false).contains("its directory is empty"));
        assertTrue(refused(false, unnamed, true, true).contains("--replicas=adopt"));
        assertTrue(refused(false, three, false, false).contains("knowledge.replica.key.file"));
    }
}
