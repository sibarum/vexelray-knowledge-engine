package dev.vexelray.knowledge.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M6, G1: which addresses keep a link on this machine, where a server may listen in clear. */
final class ListenTest {

    @Test
    void inVmUdsAndLoopbackTcpAreLocalAndNothingElseIs() {
        assertTrue(SessionsStarter.loopbackOrLocal("local:x"));
        assertTrue(SessionsStarter.loopbackOrLocal("uds:/tmp/k.sock"));
        assertTrue(SessionsStarter.loopbackOrLocal("tcp:127.0.0.1:0"));
        assertTrue(SessionsStarter.loopbackOrLocal("tcp:127.3.4.5:9000"));
        assertTrue(SessionsStarter.loopbackOrLocal("tcp:[::1]:9000"));
        assertTrue(SessionsStarter.loopbackOrLocal("tcp:localhost:9000"));
        assertFalse(SessionsStarter.loopbackOrLocal("tcp:0.0.0.0:9000"));
        assertFalse(SessionsStarter.loopbackOrLocal("tcp:[::]:9000"));
        assertFalse(SessionsStarter.loopbackOrLocal("tcp:10.1.2.3:9000"));
        assertFalse(SessionsStarter.loopbackOrLocal("tcp:no-such-host.invalid:9000"));
    }
}
