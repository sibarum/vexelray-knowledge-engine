package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.ShardStatus;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.link.LinkState;

/**
 * The server's view of its shard (slice R plan §6.4): it hears the shard's {@link ShardStatus} and the link's
 * {@link LinkState}, and prints both, one line each. A lost shard that has used up its restarts stops the server by the
 * runtime's {@code required} rule, not by anything here.
 */
@Daemon(name = "supervisor")
public final class Supervisor {

    private volatile ShardStatus last;

    public Supervisor() {
    }

    @Subscribe
    public void status(ShardStatus status) {
        last = status;
        System.out.println("shard " + status.shard() + " " + status.state() + ", recovered to " + status.recoveredTo()
                + ", generator " + status.generator() + ", replica " + status.replica()
                + (status.leads() ? " leads in term " : " follows in term ") + status.term());
    }

    @Subscribe
    public void link(LinkState state) {
        System.out.println("link " + state.runtime() + " " + state.state());
    }

    /** The last status heard, or null before any. */
    public ShardStatus last() {
        return last;
    }
}
