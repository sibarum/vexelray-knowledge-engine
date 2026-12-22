package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.server.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

/** The client acceptance binary and the server's, as JVM programs (slice 5 plan §1 item 8). */
final class ClientWorkloadTest {

    @TempDir
    Path dir;

    static List<String> java(Class<?> main) {
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), main.getName());
    }

    @Test
    void theWorkloadPassesOverUds() throws Exception {
        Clients.runsTheWorkload(java(Server.class), java(ClientWorkload.class), dir, "uds");
    }

    @Test
    void theWorkloadPassesOverTcp() throws Exception {
        Clients.runsTheWorkload(java(Server.class), java(ClientWorkload.class), dir, "tcp");
    }

    @Test
    void theClientLogsInByATokenOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.logsInByToken(java(Server.class), java(ClientWorkload.class), dir.resolve(over), over);
        }
    }

    /** Slice 6 plan §1 item 10. */
    @Test
    void aPriorityTransactionOutlivesTheDeadlineOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.claims(java(Server.class), java(ClientWorkload.class), dir.resolve(over), over);
        }
    }

    /** Slice 6 plan §1 items 8 to 10. */
    @Test
    void anEmbedderChangesTheModelOverUdsAndTcp() throws Exception {
        for (String over : List.of("uds", "tcp")) {
            Clients.embeds(java(Server.class), java(ClientWorkload.class), dir.resolve(over), over);
        }
    }

    @Test
    void priorityAndAnEmbedderEmbedded() throws Exception {
        Clients.claimsAndEmbedsEmbedded(java(ClientWorkload.class), dir);
    }

    @Test
    void theWorkloadPassesEmbedded() throws Exception {
        Clients.runsTheWorkloadEmbedded(java(ClientWorkload.class), dir);
    }

    @Test
    void theServerKeepsEveryAcknowledgedCommitOfAKilledClient() throws Exception {
        Clients.killAndVerify(java(Server.class), java(ClientWorkload.class), dir.resolve("kill"), "tcp", 3, 200);
    }
}
