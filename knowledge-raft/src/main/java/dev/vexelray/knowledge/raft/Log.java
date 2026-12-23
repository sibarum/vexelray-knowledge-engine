package dev.vexelray.knowledge.raft;

import java.util.List;

/** Where a leader reads records again that a follower lacks: the host's log on disk. */
public interface Log {

    /**
     * The records from {@code from} to {@code to}, both included, stopping early once they come to {@code bytes}, but
     * at least one. Only records reported {@link Input.Forced} and not yet {@link Input.Dropped} are asked for.
     *
     * @return them in order; empty if they cannot be had at the moment, and the core asks again at the next heartbeat
     */
    List<Entry> read(long from, long to, int bytes);
}
