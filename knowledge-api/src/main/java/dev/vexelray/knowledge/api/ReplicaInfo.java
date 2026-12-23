package dev.vexelray.knowledge.api;

/**
 * One of a shard's replicas, as {@link Replicas#list()} shows it (architecture.md §8).
 *
 * @param number  its number
 * @param leads   whether it leads the shard, and serves reads and commits
 * @param term    the term it leads in, or the leader does
 * @param records how much of the leader's log it is known to have on disk
 * @param behind  how many records it lacks
 * @param silent  for how many milliseconds the leader has heard nothing of it; 0 for the leader
 * @param copying it lacks more than the leader's log still has, and is being sent a copy of the segments
 */
public record ReplicaInfo(int number, boolean leads, long term, long records, long behind, long silent,
                          boolean copying) {
}
