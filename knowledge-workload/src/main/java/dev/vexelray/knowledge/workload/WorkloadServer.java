package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.acceptance.WorkloadShard;
import dev.vexelray.knowledge.server.ServerStarter;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Spawn;
import dev.vexelray.runtime.api.VexelRuntime;
import dev.vexelray.runtime.host.Headless;

/**
 * The acceptance binary, {@code knowledge-workload} (slice R plan §6.5, §1 items 5 and 6): an acceptance server that
 * spawns the workload's shard-replica runtime and ends with its result. The shard runs as a child process over UDS,
 * restarted up to three times if it fails while running, which the kill test relies on; {@code --spawn.shard.in=same}
 * runs it in the server's JVM. The server's {@code Supervisor} prints the shard's status and the link's state.
 *
 * <p>Usage: {@code knowledge-workload --knowledge.dir=<dir> --workload.part=<part> --workload.phase=<phase>}, the
 * shard's settings, passed on to it. A phase prints {@code ok ...} and exits 0, or prints its failure and exits 1. The
 * kill test's writer ({@code --workload.part=kill --workload.phase=write}) prints {@code [shard] acked <n>} until
 * killed.
 */
@VexelRuntime(name = "acceptance", starters = {ServerStarter.class, WorkloadServer.Parts.class})
@Spawn(runtime = WorkloadShard.class, name = "shard", in = Spawn.In.CHILD_PROCESS, over = Spawn.Over.UDS, restarts = 3)
public final class WorkloadServer {

    private WorkloadServer() {
    }

    public static void main(String[] args) {
        Headless.run(new WorkloadServerWiring(), args);
    }

    /** The acceptance server's own part: the {@link Conductor}. */
    @Configuration(daemons = Conductor.class)
    public static final class Parts {
        public Parts() {
        }
    }
}
