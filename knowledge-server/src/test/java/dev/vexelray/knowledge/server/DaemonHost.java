package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.StepDaemon;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.testkit.Hosts;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Runtimes;

import java.io.IOException;
import java.util.List;

/**
 * The suites' shard on daemons (slice R plan W3, §1 item 3): each engine a suite opens is a {@link SuiteShard} runtime,
 * launched through the two-runtime harness, its steps run by the production daemons on wakes alone. Registered as the
 * testkit's {@link Hosts.Host} service in this module's tests, which run the testkit's suites from its test jar.
 *
 * <p>Closing the engine stops the runtime as an operator would; the runtime closes the shard after its daemons have
 * stopped. It fails, as {@code LocalDriver.failure()} makes a suite fail, if a step failed or the runtime did not close
 * in order.
 */
public final class DaemonHost implements Hosts.Host {

    private static final java.util.concurrent.atomic.AtomicLong NEXT = new java.util.concurrent.atomic.AtomicLong();

    public DaemonHost() {
    }

    @Override
    public ShardEngine open(FileIO io, ShardSettings settings) throws IOException {
        SuiteShardWiring wiring = new SuiteShardWiring();
        String key = SuiteStarter.hand(io, settings);
        Runtimes.Running running;
        try {
            running = Runtimes.of(wiring).launch("--suite.shard=" + key,
                    "--accept.clients.address=local:knowledge-daemons-" + ProcessHandle.current().pid() + "-"
                            + NEXT.incrementAndGet());
        } finally {
            SuiteStarter.forget(key);
        }
        if (!running.started()) {
            throw new IOException("the suite's shard-replica runtime did not start: status "
                    + running.status(Runtimes.CLOSE));
        }
        List<StepDaemon> daemons = List.of(wiring.sequencerDaemon(), wiring.flusherDaemon(), wiring.compactorDaemon(),
                wiring.builderDaemon(), wiring.vectorsDaemon());
        return new ShardEngine(wiring.shard(), new AutoCloseable() {
            private boolean closed;

            @Override
            public synchronized void close() {
                if (closed) {
                    return;
                }
                closed = true;
                int status = running.stop();
                for (StepDaemon d : daemons) {
                    if (d.failure() != null) {
                        throw new AssertionError("the " + d.name() + " step failed on its daemon", d.failure());
                    }
                }
                if (status != 0) {
                    throw new AssertionError("the suite's shard-replica runtime closed with status " + status);
                }
            }
        });
    }
}
