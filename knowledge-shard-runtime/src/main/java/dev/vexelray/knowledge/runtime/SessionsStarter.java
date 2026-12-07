package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Configuration;

/**
 * The server's sessions, for a runtime to list as a starter beside {@link ShardStarter} (slice 5 plan §6.2, C-2): the
 * {@link Sessions} daemon, which answers the clients that come by the runtime's accept end. The entry that lists it
 * declares the end, {@code @Accept(name = "clients")}, listening at the setting {@code accept.clients.address}.
 */
@Configuration(daemons = Sessions.class)
public final class SessionsStarter {

    public SessionsStarter() {
    }
}
