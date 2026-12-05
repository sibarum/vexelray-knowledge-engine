package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.shard.Driver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.io.IOException;
import java.util.ServiceLoader;

/**
 * Where the suites' shard runs (slice R plan W3, §1 item 3). The suites open their engine here, not with
 * {@code ShardEngine.open}, so the same compiled suites run on two hosts without being copied:
 *
 * <ul>
 *   <li><b>Here, in {@code knowledge-testkit}:</b> on the {@link LocalDriver} the suite passes, as they always have.</li>
 *   <li><b>In {@code knowledge-server}:</b> on the step daemons of a shard-replica runtime, launched through the
 *   runtime's two-runtime harness ({@code Runtimes}). That module runs this module's test jar with a {@link Host}
 *   registered as a service, and the suite's driver is then never started. A step that fails, or a runtime that does
 *   not close in order, fails the test as the engine closes.</li>
 * </ul>
 *
 * <p>The host is looked up once, as a {@link ServiceLoader} service: test code only, as the suites are.
 */
public final class Hosts {

    /** A host for the suites' shard, other than the suite's own driver. */
    public interface Host {

        /**
         * Opens, recovering, a shard in {@code io} with {@code settings}, and returns an engine over it whose close
         * closes the shard and whatever runs its steps, and fails if a step failed.
         */
        ShardEngine open(FileIO io, ShardSettings settings) throws IOException;
    }

    private static final Host HOST = ServiceLoader.load(Host.class).findFirst().orElse(null);

    private Hosts() {
    }

    /** What runs the suites' steps: the suite's driver, or the host registered. */
    public static String name() {
        return HOST == null ? "the suite's driver" : HOST.getClass().getSimpleName();
    }

    /**
     * Opens, recovering, a shard in {@code io} with {@code settings}, with its steps run by {@code driver}, or by the
     * registered host if there is one. Where it is the host, {@code driver} is never started.
     */
    public static ShardEngine open(FileIO io, ShardSettings settings, Driver driver) throws IOException {
        return HOST == null ? ShardEngine.open(io, settings, driver) : HOST.open(io, settings);
    }
}
