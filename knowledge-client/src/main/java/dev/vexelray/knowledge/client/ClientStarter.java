package dev.vexelray.knowledge.client;

import dev.vexelray.runtime.api.Configuration;

/** The client runtime's parts (slice 5 plan §6.3): its {@link ClientLink}. */
@Configuration(daemons = ClientLink.class)
public final class ClientStarter {

    public ClientStarter() {
    }
}
