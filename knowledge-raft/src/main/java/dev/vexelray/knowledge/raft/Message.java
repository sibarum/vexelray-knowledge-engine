package dev.vexelray.knowledge.raft;

import java.util.List;

/**
 * What replicas say to each other. Any may be lost, late, repeated or out of order. Each carries its sender's term:
 * whoever hears a later one than its own follows it, and whoever hears an earlier one says so.
 */
public sealed interface Message {

    /** The replica that sent it. */
    int from();

    /** The replica it is for. */
    int to();

    /** The sender's term. */
    long term();

    /**
     * Asks for a vote.
     *
     * @param trial     asks only whether it could win the term after {@link #term()}, before it raises its own: a
     *                  replica cut off from the rest then never disturbs them with a high term when it is back
     * @param lastIndex the last record in the sender's log
     * @param lastTerm  that record's term
     */
    record AskVote(int from, int to, long term, boolean trial, long lastIndex, long lastTerm) implements Message {
    }

    /** Answers {@link AskVote}. */
    record Voted(int from, int to, long term, boolean trial, boolean granted) implements Message {
    }

    /**
     * A leader's records, or with none its heartbeat.
     *
     * @param prevIndex the index before the first of {@code entries}, in the leader's log
     * @param prevTerm  the term of the record there: a follower with another refuses
     * @param committed the leader's committed index
     * @param entries   the records after {@code prevIndex}
     */
    record Append(int from, int to, long term, long prevIndex, long prevTerm, long committed, List<Entry> entries)
            implements Message {

        public Append {
            entries = List.copyOf(entries);
        }

        /** The index of the last record it speaks for. */
        long end() {
            return prevIndex + entries.size();
        }
    }

    /**
     * Answers {@link Append}, and says so again when more is on disk.
     *
     * @param matches whether the follower has the record before the ones sent
     * @param prev    the {@code prevIndex} answered
     * @param index   if it matches, up to where the follower's log is the leader's and forced; if not, where the leader
     *                should try before
     */
    record Appended(int from, int to, long term, boolean matches, long prev, long index) implements Message {
    }

    /** A leader handing over tells a follower that has its whole log to ask for votes at once. */
    record StandNow(int from, int to, long term) implements Message {
    }
}
