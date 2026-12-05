package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.runtime.api.VexelRuntime;

/**
 * The shard-replica runtime the suites run on (slice R plan W3): the shard's own starter, with {@link SuiteStarter}
 * giving it the suite's files and settings in place of the directory and settings it would read from its command line.
 * Everything else, the daemons, the wakes, the timer and the shard's opening and closing, is the production one.
 */
@VexelRuntime(name = "suite-shard", starters = {ShardStarter.class, SuiteStarter.class})
final class SuiteShard {

    private SuiteShard() {
    }
}
