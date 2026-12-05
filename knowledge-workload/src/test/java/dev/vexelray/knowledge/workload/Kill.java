package dev.vexelray.knowledge.workload;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The kill test (slice 1 plan §8.4), made to drive the runtime (slice R plan §1 item 6). The acceptance server runs the
 * kill test's writer in its shard, a child process with restarts. The test reads the writer's acknowledgements from the
 * child's output, which the server relays as {@code [shard] acked <n>}. Each round it kills the child's process
 * mid-workload; the server reports the link down and restarts the shard, the restarted shard recovers and its status
 * reaches the server, and the writer acknowledges on from what survived. Then the whole tree is killed, and a run of the
 * kill test's check finds every acknowledged row, in whole commits.
 */
final class Kill {

    static final long WAIT = TimeUnit.SECONDS.toNanos(60);

    private Kill() {
    }

    /** A process's output, line by line, read on a thread of the test's so the test can wait with a timeout. */
    static final class Output {
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final List<String> all = java.util.Collections.synchronizedList(new ArrayList<>());

        Output(Process p) {
            Thread.ofPlatform().daemon().name("kill-output").start(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(),
                        StandardCharsets.UTF_8))) {
                    for (String line; (line = r.readLine()) != null; ) {
                        all.add(line);
                        lines.add(line);
                    }
                } catch (java.io.IOException ignored) {
                    // the process was killed
                }
            });
        }

        /** The next line, or a failure naming everything printed so far. */
        String next() throws InterruptedException {
            String line = lines.poll(WAIT, TimeUnit.NANOSECONDS);
            assertTrue(line != null, () -> "the server printed nothing more; it printed:\n" + printed());
            return line;
        }

        String printed() {
            synchronized (all) {
                return String.join("\n", all);
            }
        }
    }

    /** The shard's process: the server's child, not a console host Windows starts beside it. */
    static ProcessHandle shard(Process server) {
        long deadline = System.nanoTime() + WAIT;
        while (System.nanoTime() < deadline) {
            List<ProcessHandle> children = server.children()
                    .filter(c -> !c.info().command().orElse("").toLowerCase(Locale.ROOT).endsWith("conhost.exe"))
                    .toList();
            if (children.size() == 1) {
                return children.getFirst();
            }
            Thread.onSpinWait();
        }
        throw new AssertionError("the server has no single shard process: " + server.children().toList());
    }

    /**
     * @param program the binary's command, before its arguments: a {@code java} invocation or the native binary
     * @param kills   how many times the shard is killed and restarted (the server allows three)
     * @param acks    acknowledgements read before each kill, and after the last restart
     */
    static void killAndVerify(List<String> program, Path dir, int kills, int acks) throws Exception {
        List<String> write = new ArrayList<>(program);
        write.addAll(List.of("--knowledge.dir=" + dir, "--workload.part=kill", "--workload.phase=write"));
        Process server = new ProcessBuilder(write).redirectErrorStream(true).start();
        List<ProcessHandle> tree = new ArrayList<>();
        long lastAcked = -1;
        try {
            Output out = new Output(server);
            int opened = 0;
            for (int round = 0; round <= kills; round++) {
                int seen = 0;
                boolean open = false;
                boolean down = round == 0;
                while (seen < acks || !open) {
                    String line = out.next();
                    if (line.startsWith("[shard] acked ")) {
                        long n = Long.parseLong(line.substring("[shard] acked ".length()));
                        long before = lastAcked;
                        assertTrue(n > before, () -> "acknowledged " + n + " after " + before);
                        lastAcked = n;
                        // The child's output and the server's own lines reach the test by different ways, and a
                        // killed shard's last acknowledgements can still be on their way: a round counts those
                        // after the restarted shard's status has reached the server.
                        if (open) {
                            seen++;
                        }
                    } else if (line.startsWith("shard shard OPEN")) {
                        assertTrue(down, () -> "the shard opened again with no loss reported:\n" + out.printed());
                        open = true;
                        opened++;
                    } else if (line.startsWith("link shard ") && !line.equals("link shard connected")) {
                        down = true;
                    }
                }
                if (round < kills) {
                    ProcessHandle shard = shard(server);
                    tree.add(shard);
                    shard.destroyForcibly();                // mid-workload: it is committing as fast as it can
                    assertTrue(shard.onExit().get(1, TimeUnit.MINUTES) != null, "the shard did not die");
                }
            }
            assertEquals(kills + 1, opened, "the shard opened once, then once after each kill:\n" + out.printed());
        } finally {
            server.descendants().forEach(tree::add);
            tree.add(server.toHandle());
            tree.forEach(ProcessHandle::destroyForcibly);   // the server and its shard, mid-workload
            for (ProcessHandle p : tree) {
                p.onExit().get(1, TimeUnit.MINUTES);
            }
        }

        String result = WorkloadTest.run(program, dir, "kill", "verify", "child");
        long rows = Long.parseLong(result);
        assertTrue(rows >= lastAcked + 1, rows + " rows, but " + (lastAcked + 1) + " were acknowledged");
    }
}
