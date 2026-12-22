package dev.vexelray.knowledge.workload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

/**
 * Slice 5 plan §1 item 8 on the native binaries, both built by {@code -Pnative} with empty reachability config: the
 * client's against the server's over UDS and TCP, the client's with the engine embedded, and the client killed.
 */
final class ClientWorkloadNativeTest {

    @TempDir
    Path dir;

    static List<String> server() {
        return WorkloadNativeTest.binary("native.server");
    }

    static List<String> client() {
        return WorkloadNativeTest.binary("native.client");
    }

    @Test
    void theWorkloadPassesOverUds() throws Exception {
        Clients.runsTheWorkload(server(), client(), dir, "uds");
    }

    @Test
    void theWorkloadPassesOverTcp() throws Exception {
        Clients.runsTheWorkload(server(), client(), dir, "tcp");
    }

    /** M6 plan §1 item 9: the client binary logs in by a token, as by a password above. */
    @Test
    void theClientLogsInByATokenOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.logsInByToken(server(), client(), dir.resolve(over), over);
        }
    }

    /** Slice 6 plan §1 item 10. */
    @Test
    void aPriorityTransactionOutlivesTheDeadlineOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.claims(server(), client(), dir.resolve(over), over);
        }
    }

    /** Slice 6 plan §1 items 8 to 10. */
    @Test
    void anEmbedderChangesTheModelOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.embeds(server(), client(), dir.resolve(over), over);
        }
    }

    @Test
    void priorityAndAnEmbedderEmbedded() throws Exception {
        Clients.claimsAndEmbedsEmbedded(client(), dir);
    }

    @Test
    void theWorkloadPassesEmbedded() throws Exception {
        Clients.runsTheWorkloadEmbedded(client(), dir);
    }

    @Test
    void theServerKeepsEveryAcknowledgedCommitOfAKilledClient() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.killAndVerify(server(), client(), dir.resolve("kill-" + over), over, 3, 300);
        }
    }
}
