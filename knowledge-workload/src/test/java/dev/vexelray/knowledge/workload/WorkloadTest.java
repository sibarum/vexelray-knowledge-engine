package dev.vexelray.knowledge.workload;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The acceptance binary as a JVM program (slice R plan §6.5): the workload's every part and phase, each a run of the
 * binary on a shard restarted since the last, with the shard in the server's JVM and as a child process; and the kill
 * test through the server's restarts.
 */
final class WorkloadTest {

    @TempDir
    Path dir;

    static List<String> java() {
        return List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), WorkloadServer.class.getName());
    }

    /** What each part's phases find. */
    static final Map<String, List<String>> FOUND = Map.of(
            "things", List.of("1000", "1000", "111"),
            "entities", List.of("entities", "entities", "entities"),
            "vectors", List.of("vectors", "vectors", "vectors"));

    /**
     * Runs one phase of {@code part}, with the shard {@code in} the server's JVM ({@code same}) or a child process; it
     * must print {@code ok <part> <phase> <found>} and exit 0 within two minutes. Answers what it found.
     */
    static String run(List<String> program, Path dir, String part, String phase, String in) throws Exception {
        List<String> command = new ArrayList<>(program);
        command.addAll(List.of("--knowledge.dir=" + dir, "--workload.part=" + part, "--workload.phase=" + phase,
                "--spawn.shard.in=" + in));
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] bytes = p.getInputStream().readAllBytes();
        assertTrue(p.waitFor(2, TimeUnit.MINUTES), "the workload did not finish");
        String out = new String(bytes, StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), part + " " + phase + ":\n" + out);
        String prefix = "ok " + part + " " + phase + " ";
        String ok = out.lines().filter(l -> l.startsWith(prefix)).findFirst().orElse(null);
        assertTrue(ok != null, "no result line for " + part + " " + phase + ":\n" + out);
        assertTrue(out.lines().anyMatch(l -> l.startsWith("shard shard OPEN")),
                "the shard's status reached the server:\n" + out);
        return ok.substring(prefix.length());
    }

    /** Every part's three phases, each part on its own shard. */
    static void runsTheWorkload(List<String> program, Path dir, String in) throws Exception {
        for (Map.Entry<String, List<String>> part : FOUND.entrySet()) {
            for (int phase = 1; phase <= 3; phase++) {
                assertEquals(part.getValue().get(phase - 1),
                        run(program, dir.resolve(part.getKey()), part.getKey(), Integer.toString(phase), in));
            }
        }
    }

    @Test
    void theWorkloadPassesWithTheShardInTheServersJvm() throws Exception {
        runsTheWorkload(java(), dir, "same");
    }

    @Test
    void theWorkloadPassesWithTheShardAsAChildProcess() throws Exception {
        runsTheWorkload(java(), dir, "child");
    }

    /** Slice R plan §1 item 6, on the JVM program. */
    @Test
    void theShardSurvivesBeingKilledAndRestarted() throws Exception {
        Kill.killAndVerify(java(), dir.resolve("kill"), 3, 200);
    }
}
