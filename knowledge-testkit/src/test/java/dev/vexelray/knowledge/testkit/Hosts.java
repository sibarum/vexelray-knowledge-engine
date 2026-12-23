package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.shard.Driver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Assumptions;

import java.io.IOException;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Where the suites' shard runs (slice R plan W3, §1 item 3; slice 5 plan W2, §1 item 2). The suites open their engine
 * here, not with {@code ShardEngine.open}, so the same compiled suites run on several hosts without being copied:
 *
 * <ul>
 *   <li><b>Here, in {@code knowledge-testkit}:</b> on the {@link LocalDriver} the suite passes, as they always have.</li>
 *   <li><b>In {@code knowledge-server}:</b> on the step daemons of a shard-replica runtime, launched through the
 *   runtime's two-runtime harness ({@code Runtimes}), or behind a client runtime linked to that one in the JVM, as an
 *   application would call a server. That module runs this module's test jar with {@link Host}s registered as
 *   services, and the suite's driver is then never started. A step that fails, or a runtime that does not close in
 *   order, fails the test as the engine closes.</li>
 * </ul>
 *
 * <p>The host is looked up once, as a {@link ServiceLoader} service: test code only, as the suites are. Where several
 * are registered, the system property {@code knowledge.host} names the one, by its simple class name; without it, the
 * first.
 *
 * <p>A suite holds an {@link Engine}. What only an engine in this process can do, such as forcing the planner's choice
 * or reading the shard's counters, goes through {@link #inProcess}, which skips the test on a host where the engine is
 * across a link.
 */
public final class Hosts {

    /** A host for the suites' shard, other than the suite's own driver. */
    public interface Host {

        /**
         * Opens, recovering, a shard in {@code io} with {@code settings}, and returns an engine over it whose close
         * closes the shard and whatever runs its steps, and fails if a step failed.
         */
        Engine open(FileIO io, ShardSettings settings) throws IOException;

        /**
         * An engine over {@code owner}'s shard acting as {@code role} (M6), which may log in: in this process, the
         * shard's engine as that role; across a link, a new client logged in as it. Closed with {@code owner}.
         */
        default Engine as(Engine owner, String role) {
            return inProcess(owner).as(role);
        }
    }

    private static final Host HOST = pick();

    private Hosts() {
    }

    private static Host pick() {
        List<Host> hosts = ServiceLoader.load(Host.class).stream().map(ServiceLoader.Provider::get).toList();
        String wanted = System.getProperty("knowledge.host", "");
        if (wanted.isEmpty()) {
            return hosts.isEmpty() ? null : hosts.getFirst();
        }
        return hosts.stream().filter(h -> h.getClass().getSimpleName().equals(wanted)).findFirst()
                .orElseThrow(() -> new IllegalStateException("no host " + wanted + " is registered, of "
                        + hosts.stream().map(h -> h.getClass().getSimpleName()).toList()));
    }

    /** What runs the suites' steps: the suite's driver, or the host registered. */
    public static String name() {
        return HOST == null ? "the suite's driver" : HOST.getClass().getSimpleName();
    }

    /**
     * Opens, recovering, a shard in {@code io} with {@code settings}, with its steps run by {@code driver}, or by the
     * registered host if there is one. Where it is the host, {@code driver} is never started.
     */
    public static Engine open(FileIO io, ShardSettings settings, Driver driver) throws IOException {
        return HOST == null ? ShardEngine.open(io, settings, driver) : HOST.open(io, settings);
    }

    /** Skips a test that opens the suite's files itself, where they are one of several replicas' (slice 7). */
    public static void opensAlone() {
        Assumptions.assumeTrue(!name().equals("ReplicaHost"), "opens a store by itself, which here is one of three");
    }

    /**
     * An engine over {@code owner}'s shard acting as {@code role}, a role that may log in (M6): through the host, so a
     * suite checks grants over a link as it does in process. It is closed with {@code owner}.
     */
    public static Engine as(Engine owner, String role) {
        return HOST == null ? inProcess(owner).as(role) : HOST.as(owner, role);
    }

    /** The engine as one in this process; the test is skipped where it is not, as across a link. */
    public static ShardEngine inProcess(Engine e) {
        Assumptions.assumeTrue(e instanceof ShardEngine, "needs the engine in this process, not on " + name());
        return (ShardEngine) e;
    }
}
