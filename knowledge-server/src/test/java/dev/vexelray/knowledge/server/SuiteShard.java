package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.SessionsStarter;
import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.runtime.api.Accept;
import dev.vexelray.runtime.api.VexelRuntime;

/**
 * The shard-replica runtime the suites run on (slice R plan W3): the shard's own starter, with {@link SuiteStarter}
 * giving it the suite's files and settings in place of the directory and settings it would read from its command line.
 * Everything else, the daemons, the wakes, the timer and the shard's opening and closing, is the production one.
 *
 * <p>It also holds the server's {@code Sessions} and an accept end named {@code clients}, at
 * {@code accept.clients.address}, which {@link ClientHost} connects a client runtime to (slice 5 plan W2). One runtime
 * serves both hosts because a compilation holds one runtime entry; {@link DaemonHost} connects no client, and its
 * sessions daemon waits idle.
 */
@VexelRuntime(name = "suite-shard", starters = {ShardStarter.class, SuiteStarter.class, SessionsStarter.class})
@Accept(name = "clients", outbox = 4096)
final class SuiteShard {

    private SuiteShard() {
    }
}
