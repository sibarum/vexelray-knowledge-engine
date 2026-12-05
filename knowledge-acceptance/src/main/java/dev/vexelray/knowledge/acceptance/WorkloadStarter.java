package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Provides;

/**
 * The workload's parts, listed beside the shard's own starter: its daemon, and the workload's small shard settings in
 * place of the shard's defaults, so a run rolls the log, flushes and compacts.
 */
@Configuration(daemons = WorkloadDaemon.class)
public final class WorkloadStarter {

    public WorkloadStarter() {
    }

    @Provides
    public ShardSettings settings() {
        return Workload.SETTINGS;
    }
}
