package dev.vexelray.knowledge.txn;

import java.util.List;

/**
 * Where a replica stands now ({@link Shard#replication()}).
 *
 * @param self      its number
 * @param members   all of them
 * @param leads     whether it serves reads and commits: it was elected, and has waited out the last leader's lease
 * @param elected   whether it was elected, though it may not serve yet
 * @param term      its term
 * @param leader    the leader it knows of, itself perhaps; 0 if none
 * @param last      the last record in its log
 * @param applied   the last it has applied
 * @param followers if it was elected, what it knows of the others
 */
public record Replication(int self, List<Integer> members, boolean leads, boolean elected, long term, int leader,
                          long last, long applied, List<Follower> followers) {

    /**
     * A follower, as its leader knows it.
     *
     * @param position how much of the leader's log it is known to have on disk
     * @param silent   for how many milliseconds it has said nothing
     * @param copying  it lacks what the leader's log no longer has, and needs a copy of the segments
     */
    public record Follower(int id, long position, long silent, boolean copying) {
    }

    public Replication {
        members = List.copyOf(members);
        followers = List.copyOf(followers);
    }
}
