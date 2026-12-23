package dev.vexelray.knowledge.raft;

/**
 * What a replica must remember of elections across a restart.
 *
 * @param term the latest term it has seen
 * @param to   the replica it voted for in it; 0 if none
 */
public record Ballot(long term, int to) {

    public Ballot {
        if (term < 0 || to < 0) {
            throw new IllegalArgumentException("a ballot in term " + term + " for " + to);
        }
    }
}
