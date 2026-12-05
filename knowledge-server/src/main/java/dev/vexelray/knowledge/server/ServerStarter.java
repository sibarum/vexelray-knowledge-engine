package dev.vexelray.knowledge.server;

import dev.vexelray.runtime.api.Configuration;

/** The server runtime's parts (slice R plan §6.4): its {@link Supervisor}. */
@Configuration(daemons = Supervisor.class)
public final class ServerStarter {

    public ServerStarter() {
    }
}
