package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.runtime.SessionsStarter;
import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.runtime.api.Accept;
import dev.vexelray.runtime.api.Spawn;
import dev.vexelray.runtime.api.VexelRuntime;
import dev.vexelray.runtime.host.Headless;

/**
 * The shard-replica runtime (slice R plan §6.3): one shard, its steps hosted by daemons, built from
 * {@link ShardStarter}. Not marked spawned: it runs alone too (R-9), and the server spawns it (§6.4). Its entry has a
 * module of its own because the runtime compiles one entry per compilation, a child's before its parent's;
 * {@code knowledge-server} depends on it, so the two are still one binary (R-3). {@code knowledge-shard-runtime} is
 * the library of parts it lists.
 *
 * <p>It answers clients (slice 5 plan §6.2, C-2): {@link SessionsStarter}'s sessions, at the accept end
 * {@code clients}, listening at the setting {@code accept.clients.address} ({@code tcp:<host>:<port>},
 * {@code uds:<path>} or {@code local:<name>}). Given to the server, the setting reaches the shard it spawns. Without
 * it the end listens on loopback TCP at a port the system picks, and logs which.
 */
@VexelRuntime(name = "shard", starters = {ShardStarter.class, SessionsStarter.class})
@Accept(name = "clients", over = Spawn.Over.TCP, outbox = 4096)
public final class ShardReplica {

    private ShardReplica() {
    }

    public static void main(String[] args) {
        Headless.run(new ShardReplicaWiring(), args);
    }
}
