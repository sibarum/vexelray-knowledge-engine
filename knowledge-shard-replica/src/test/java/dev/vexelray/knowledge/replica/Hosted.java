package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.runtime.StepDaemon;
import dev.vexelray.runtime.host.Headless;
import dev.vexelray.runtime.host.HeadlessHost;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The shard-replica runtime run in this JVM, on a thread of the test's, as a spawned runtime is: no fault policy and no
 * exit. The test reaches its parts through the generated wiring, which is in this package.
 */
final class Hosted implements AutoCloseable {

    final ShardReplicaWiring wiring = new ShardReplicaWiring();
    private volatile HeadlessHost host;
    private volatile int status = -1;
    private final Thread thread;

    Hosted(Path dir, String... settings) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        Headless headless = Headless.host().spawned().at(Headless.Point.RUNNING, h -> {
            host = h;
            running.countDown();
        });
        List<String> args = new ArrayList<>(List.of("--knowledge.dir=" + dir));
        args.addAll(List.of(settings));
        thread = Thread.ofPlatform().name("shard-replica").start(() -> {
            status = headless.launch(wiring, args.toArray(String[]::new));
            running.countDown();
        });
        if (!running.await(60, TimeUnit.SECONDS) || host == null) {
            throw new AssertionError("the shard-replica runtime did not start: status " + status);
        }
    }

    Engine engine() {
        return wiring.engine();
    }

    List<StepDaemon> daemons() {
        return List.of(wiring.sequencerDaemon(), wiring.flusherDaemon(), wiring.compactorDaemon(),
                wiring.builderDaemon(), wiring.vectorsDaemon());
    }

    /** Each step's calls so far, by name. */
    Map<String, Long> calls() {
        Map<String, Long> calls = new LinkedHashMap<>();
        for (StepDaemon d : daemons()) {
            calls.put(d.name(), d.calls());
        }
        return calls;
    }

    /** Waits until no step has been called for {@code quietMillis}, and returns the calls then. */
    Map<String, Long> awaitQuiet(long quietMillis, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        Map<String, Long> last = calls();
        long since = System.nanoTime();
        while (System.nanoTime() < deadline) {
            Thread.sleep(20);
            Map<String, Long> now = calls();
            if (!now.equals(last)) {
                last = now;
                since = System.nanoTime();
            } else if (System.nanoTime() - since >= quietMillis * 1_000_000L) {
                return now;
            }
        }
        throw new AssertionError("the steps never went quiet: " + last);
    }

    /** Stops the runtime as an operator would, and returns its exit status. */
    int stop() throws InterruptedException {
        host.stop();
        thread.join(TimeUnit.SECONDS.toMillis(60));
        if (thread.isAlive()) {
            throw new AssertionError("the shard-replica runtime did not stop");
        }
        return status;
    }

    @Override
    public void close() throws InterruptedException {
        if (thread.isAlive()) {
            stop();
        }
    }
}
