package dev.vexelray.knowledge.acceptance;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The kill test (slice 1 plan §8.4): start the workload writing, kill it mid-workload with
 * {@link Process#destroyForcibly()} once it has acknowledged enough commits, then verify what it left, and do it
 * again on the same directory. Every acknowledged row must be there, as part of a prefix of whole commits.
 */
final class Kill {

    private Kill() {
    }

    /** @param program the workload's command, before its arguments: a {@code java} invocation or the native binary */
    static void killAndVerify(List<String> program, Path dir, int rounds, int acks) throws Exception {
        long lastAcked = -1;
        for (int round = 0; round < rounds; round++) {
            List<String> write = new ArrayList<>(program);
            write.addAll(List.of("write", dir.toString()));
            Process p = new ProcessBuilder(write).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            int seen = 0;
            try (BufferedReader out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; seen < acks && (line = out.readLine()) != null; ) {
                    assertTrue(line.startsWith("acked "), "the writer said: " + line);
                    long n = Long.parseLong(line.substring("acked ".length()));
                    assertTrue(n > lastAcked, "acknowledged " + n + " after " + lastAcked);
                    lastAcked = n;
                    seen++;
                }
                p.destroyForcibly();                        // mid-workload: it is committing as fast as it can
                assertTrue(p.waitFor(1, TimeUnit.MINUTES), "the writer did not die");
            }
            assertEquals(acks, seen, "the writer stopped early");

            List<String> verify = new ArrayList<>(program);
            verify.addAll(List.of("verify", dir.toString()));
            Process v = new ProcessBuilder(verify).redirectErrorStream(true).start();
            assertTrue(v.waitFor(1, TimeUnit.MINUTES), "verify did not finish");
            String result = new String(v.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(0, v.exitValue(), result);
            assertTrue(result.startsWith("ok "), result);
            long rows = Long.parseLong(result.substring(3));
            assertTrue(rows >= lastAcked + 1, "round " + round + ": " + rows + " rows, but " + (lastAcked + 1)
                    + " were acknowledged");
            lastAcked = rows - 1;                           // what survived is the next round's floor
        }
    }
}
