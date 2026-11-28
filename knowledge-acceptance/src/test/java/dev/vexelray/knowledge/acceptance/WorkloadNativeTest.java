package dev.vexelray.knowledge.acceptance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workload as a native binary, built by {@code -Pnative} with empty reachability config and run as the JVM
 * program is ({@link WorkloadTest#theWorkloadRunsAsAProgram}). Run only by that profile, after the image is built.
 */
final class WorkloadNativeTest {

    @TempDir
    Path dir;

    @Test
    void theWorkloadRunsAsANativeBinary() throws Exception {
        String binary = System.getProperty("native.binary");
        Path path = Path.of(binary);
        if (!Files.exists(path)) {
            path = Path.of(binary + ".exe");
        }
        assertTrue(Files.exists(path), "no native image at " + binary);
        WorkloadTest.runs(List.of(path.toString(), dir.resolve("run").toString()));
    }
}
