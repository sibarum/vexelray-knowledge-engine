package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Provides;
import dev.vexelray.runtime.api.Setting;

/**
 * The server's sessions, for a runtime to list as a starter beside {@link ShardStarter} (slice 5 plan §6.2, C-2): the
 * {@link Sessions} daemon, which answers the clients that come by the runtime's accept end, the {@link Feeds} daemon,
 * which sends them their changefeeds, the {@link QueryJob}, which runs their queries off the {@code Sessions} thread, and the limits each session keeps to. The entry that lists it declares the end,
 * {@code @Accept(name = "clients")}, listening at the setting {@code accept.clients.address}.
 */
@Configuration(daemons = {Sessions.class, Feeds.class}, jobs = QueryJob.class)
public final class SessionsStarter {

    public SessionsStarter() {
    }

    /** What a session may hold at once (C-12). */
    @Provides
    public SessionLimits limits(@Setting(value = "knowledge.stream.inflight", def = "1000") int streamInflight) {
        return new SessionLimits(streamInflight);
    }
}
