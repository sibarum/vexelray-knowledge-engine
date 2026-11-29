package dev.vexelray.knowledge.acceptance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The workload as a JVM program: in process, and as a separate process the way the native binary is run. */
final class WorkloadTest {

    @TempDir
    Path dir;

    @Test
    void theWorkloadReadsBackEveryRecord() throws IOException {
        assertEquals(Workload.RECORDS, Workload.run(dir.resolve("run")));
    }

    @Test
    void theWorkloadRunsAsAProgram() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        runs(List.of(java.toString(), "-cp", System.getProperty("java.class.path"), Workload.class.getName(),
                dir.resolve("run").toString()));
    }

    /** The kill test (slice 1 plan §8.4) on the JVM program. */
    @Test
    void theWorkloadSurvivesBeingKilled() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Kill.killAndVerify(List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                Workload.class.getName()), dir.resolve("kill"), 3, 200);
    }

    /** Runs {@code command}, which must print {@code ok <records>} and exit 0 within a minute. */
    static void runs(List<String> command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertTrue(p.waitFor(1, TimeUnit.MINUTES), "the workload did not finish");
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, p.exitValue(), out);
        assertEquals("ok " + Workload.RECORDS, out);
    }
}
