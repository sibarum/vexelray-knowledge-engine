package dev.vexelray.knowledge.runtime;

import sibarum.probe.Log;

import java.util.ArrayDeque;

/**
 * What {@link Sessions} logs of links that drop (slice 7 plan §6.8): that sessions come back often, and what to do about
 * it, and that one ended because its client did not. It is given facts and the time in milliseconds, so a test can make
 * up both. Not thread-safe: the daemon's own.
 */
final class LinkLog {

    static final long MINUTE = 60_000;
    /** This many sessions taken up again within a minute are worth a line, and at most one line a minute. */
    static final int OFTEN = 3;
    /** Links idle for at least this long, and all for about as long, were most likely closed for being idle. */
    static final long IDLE = 5_000;

    private static final Log LOG = Log.of("knowledge.sessions");

    private record Back(long at, long idle, long away) {
    }

    private final long resume;
    private final ArrayDeque<Back> backs = new ArrayDeque<>();
    private long nextAt = Long.MIN_VALUE;
    private long goneAt = Long.MIN_VALUE;
    private int gone;

    /** @param resume {@code knowledge.session.resume}, in milliseconds */
    LinkLog(long resume) {
        this.resume = resume;
    }

    /** A session was taken up again, {@code away} after its link dropped, which had been idle for {@code idle}. */
    void back(long now, long idle, long away) {
        backs.addLast(new Back(now, idle, away));
        while (now - backs.peekFirst().at() > MINUTE) {
            backs.removeFirst();
        }
        if (backs.size() < OFTEN || now < nextAt) {
            return;
        }
        nextAt = now + MINUTE;
        long least = backs.stream().mapToLong(Back::idle).min().orElseThrow();
        long most = backs.stream().mapToLong(Back::idle).max().orElseThrow();
        long longest = backs.stream().mapToLong(Back::away).max().orElseThrow();
        LOG.warn(backs.size() + " links dropped and their sessions came back in the last minute, after up to " + longest
                + " ms. Each waited for that long, and lost nothing. The links had heard nothing from their clients for "
                + (least == most ? "" : least + " to ") + most + " ms. "
                + (least >= IDLE && most - least <= most / 10
                ? "That is always about the same: something between them, such as a proxy or a firewall, closes idle links"
                        + " after that time. Let it allow more than 10 s, as both ends send something every 10 s"
                : "Look at the network between them, and whether a proxy there is restarted or limits how long a link"
                        + " lasts"));
    }

    /** A session ended, since its client was away for as long as it may be, with {@code txns} transactions open. */
    void gone(long now, String role, int txns, int priority) {
        if (now < goneAt) {
            gone++;
            return;
        }
        goneAt = now + ReplicaLog.EVERY;
        LOG.info("a session of role " + role + " ended: its link dropped, and its client was not back within " + resume
                + " ms (knowledge.session.resume). Open in it, and abandoned: " + txns
                + (txns == 1 ? " transaction" : " transactions")
                + (priority == 0 ? "" : ", " + priority + " of them priority, whose claims are free now")
                + (gone == 0 ? "" : ". " + gone + " more ended so since the last such line"));
        gone = 0;
    }
}
