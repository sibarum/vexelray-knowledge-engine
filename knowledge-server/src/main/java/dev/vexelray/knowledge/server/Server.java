package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.replica.ShardReplica;
import dev.vexelray.runtime.api.Spawn;
import dev.vexelray.runtime.api.VexelRuntime;
import dev.vexelray.runtime.host.Headless;

/**
 * The server runtime (slice R plan §6.4, R-3): it spawns one shard-replica runtime and hears its status. The shard runs
 * as a child process over UDS, restarted up to three times if it fails while running; {@code --spawn.shard.in=same}
 * runs it in the server's JVM instead. It is required: a shard that fails to start fails the server's start, and one
 * lost for good closes the server with a non-zero status.
 *
 * <p>One binary holds both runtimes: a child process is this entry run again with {@code --runtime=shard}. The shard's
 * settings ({@code --knowledge.dir} and the rest) given to the server are passed on to the shard, which declares them.
 * Given {@code --replicas=}, it starts no server, and forms the shard's replicas instead ({@link ReplicaTool}).
 */
@VexelRuntime(name = "server", starters = ServerStarter.class)
@Spawn(runtime = ShardReplica.class, name = "shard", in = Spawn.In.CHILD_PROCESS, over = Spawn.Over.UDS, restarts = 3)
public final class Server {

    private Server() {
    }

    public static void main(String[] args) {
        if (ReplicaTool.asked(args)) {
            int status = ReplicaTool.run(args, System.out, System.err);
            if (status != 0) {
                System.exit(status);
            }
            return;
        }
        Headless.run(new ServerWiring(), InitAdmin.apply(args, System.console(), System.in));
    }
}
