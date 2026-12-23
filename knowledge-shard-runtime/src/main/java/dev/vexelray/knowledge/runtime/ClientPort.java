package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.link.Listen;
import sibarum.atchung.Sender;

/**
 * Opens the port for clients while this replica leads, and closes it while it does not (slice 7, N-13): so a client with
 * several addresses, or a proxy in front, finds the leader by which port accepts. Closing it ends the sessions there are,
 * once they have been written what they were answered. The only replica of a shard leads from its start, and opens it then.
 */
@Daemon(name = "client-port")
public final class ClientPort {

    /** The accept end that clients come to. */
    static final String CLIENTS = "clients";

    private final Shard shard;
    private final Auth auth;
    private final Sender<Listen> listen;

    public ClientPort(@Local Shard shard, @Local Auth auth, Sender<Listen> listen) {
        this.shard = shard;
        this.auth = auth;
        this.listen = listen;
    }

    @Started
    public void started() {
        SessionsStarter.mayListen(shard, auth);
        tell();
    }

    /** This replica began or ceased to lead, or is in another term. */
    @Subscribe(key = StatusDaemon.NAME)
    public void changed(Wake wake) {
        tell();
    }

    private void tell() {
        listen.send(new Listen(CLIENTS, shard.leads()));
    }
}
