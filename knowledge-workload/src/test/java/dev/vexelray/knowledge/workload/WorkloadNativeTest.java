package dev.vexelray.knowledge.workload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan §1 items 5 and 6 on the native binary, built by {@code -Pnative} with empty reachability config: the
 * workload with the shard in the server's process and as a child process, which is the binary run again with
 * {@code --runtime=shard}; and the kill test through the server's restarts.
 */
final class WorkloadNativeTest {

    @TempDir
    Path dir;

    static List<String> binary() {
        return binary("native.binary");
    }

    /** The native binary whose path, without Windows' extension, is the system property {@code property}. */
    static List<String> binary(String property) {
        String binary = System.getProperty(property);
        Path path = Path.of(binary);
        if (!Files.exists(path)) {
            path = Path.of(binary + ".exe");
        }
        assertTrue(Files.exists(path), "no native image at " + binary);
        return List.of(path.toString());
    }

    @Test
    void theWorkloadPassesWithTheShardInTheServersProcess() throws Exception {
        WorkloadTest.runsTheWorkload(binary(), dir, "same");
    }

    @Test
    void theWorkloadPassesWithTheShardAsAChildProcess() throws Exception {
        WorkloadTest.runsTheWorkload(binary(), dir, "child");
    }

    @Test
    void theNativeShardSurvivesBeingKilledAndRestarted() throws Exception {
        Kill.killAndVerify(binary(), dir.resolve("kill"), 3, 300);
    }
}
