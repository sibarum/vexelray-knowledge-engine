package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.runtime.api.VexelRuntime;

/**
 * The acceptance binary's shard (slice R plan §6.5): a shard-replica runtime, its steps on the production daemons, with
 * the {@link WorkloadDaemon} running the workload on its engine. Spawned by the acceptance server in
 * {@code knowledge-workload}; an entry of its own because the runtime compiles one per compilation, a child's first.
 */
@VexelRuntime(name = "shard", starters = {ShardStarter.class, WorkloadStarter.class})
public final class WorkloadShard {

    private WorkloadShard() {
    }
}
