package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.runtime.api.VexelRuntime;
import dev.vexelray.runtime.host.Headless;

/**
 * The shard-replica runtime (slice R plan §6.3): one shard, its steps hosted by daemons, built from
 * {@link ShardStarter}. Not marked spawned: it runs alone too (R-9), and the server spawns it (§6.4). Its entry has a
 * module of its own because the runtime compiles one entry per compilation, a child's before its parent's;
 * {@code knowledge-server} depends on it, so the two are still one binary (R-3). {@code knowledge-shard-runtime} is
 * the library of parts it lists.
 */
@VexelRuntime(name = "shard", starters = ShardStarter.class)
public final class ShardReplica {

    private ShardReplica() {
    }

    public static void main(String[] args) {
        Headless.run(new ShardReplicaWiring(), args);
    }
}
