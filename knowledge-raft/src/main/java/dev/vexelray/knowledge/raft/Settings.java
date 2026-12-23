package dev.vexelray.knowledge.raft;

/**
 * The core's timing and sizes.
 *
 * @param heartbeatMillis    a leader sends to every follower at least this often
 * @param electionMinMillis  a follower that hears nothing for a random time from this,
 * @param electionMaxMillis  up to this, asks for votes; a leader that hears from no majority for this long steps down
 * @param messageBytes       a message holds records up to about this many bytes, or a single larger one
 * @param window             messages with records sent to a follower and not yet answered
 */
public record Settings(long heartbeatMillis, long electionMinMillis, long electionMaxMillis, int messageBytes,
                       int window) {

    /** 100 ms, 1 to 2 s (slice 7 plan §6.2), 1 MiB, 64 messages. */
    public static final Settings DEFAULT = new Settings(100, 1_000, 2_000, 1 << 20, 64);

    public Settings {
        if (heartbeatMillis < 1 || electionMinMillis < 2 * heartbeatMillis || electionMaxMillis <= electionMinMillis
                || messageBytes < 1 || window < 1) {
            throw new IllegalArgumentException("heartbeat " + heartbeatMillis + " ms, election " + electionMinMillis
                    + " to " + electionMaxMillis + " ms, messages of " + messageBytes + " bytes, " + window
                    + " at once");
        }
    }
}
