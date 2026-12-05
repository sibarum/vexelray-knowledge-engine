package dev.vexelray.knowledge.replica;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan W0: the shard-replica runtime is built by the runtime's processor and answers {@code --version} with
 * the source this module was stamped with, then its stack, the engine's modules and the runtime's among it.
 */
final class ShardReplicaTest {

    static List<String> java(String... args) {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ShardReplica.class.getName()));
        command.addAll(List.of(args));
        return command;
    }

    static Properties stamp(String artifact) throws java.io.IOException {
        Properties p = new Properties();
        try (InputStream in = ShardReplicaTest.class.getClassLoader().getResourceAsStream(
                "META-INF/vexelray/build/dev.vexelray.knowledge/" + artifact + ".properties")) {
            assertTrue(in != null, artifact + " is not stamped: vexelray-build-maven-plugin's identify did not run");
            p.load(in);
        }
        return p;
    }

    @Test
    void theShardReplicaAnswersItsVersion() throws Exception {
        Properties own = stamp("knowledge-shard-replica");
        Process p = new ProcessBuilder(java("--version")).redirectErrorStream(true).start();
        List<String> lines;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            lines = r.lines().toList();
        }
        assertEquals(0, p.waitFor(), lines.toString());
        assertEquals("dev.vexelray.knowledge:knowledge-shard-replica:" + own.getProperty("version") + "@"
                + own.getProperty("source"), lines.getFirst(), lines.toString());
        Properties shard = stamp("knowledge-shard");
        assertTrue(lines.contains("  dev.vexelray.knowledge:knowledge-shard:" + shard.getProperty("version") + "@"
                + shard.getProperty("source")), "the engine's modules are on its stack, at their sources: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("  dev.vexelray.knowledge:knowledge-shard-runtime:")),
                lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("  dev.vexelray.runtime:vexelray-runtime-core:")),
                lines.toString());
    }
}
