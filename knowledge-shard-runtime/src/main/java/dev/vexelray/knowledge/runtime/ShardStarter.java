package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Configuration;

/**
 * The shard's parts, for a runtime to list as a starter (slice R plan §6.3): in time, the {@code Shard} opened and
 * recovered before any daemon is built, the {@code Engine} over it, the {@code Wakeup}, the settings and the index
 * plugins, and the daemons that host the shard's steps. Empty at W0, where only the module and its place in the stack
 * are built.
 */
@Configuration
public final class ShardStarter {

    public ShardStarter() {
    }
}
