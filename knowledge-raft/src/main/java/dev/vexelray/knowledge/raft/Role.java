package dev.vexelray.knowledge.raft;

/** What a replica is in its term. */
public enum Role {
    /** Takes its log from a leader, or waits for one. */
    FOLLOWER,
    /** Has raised the term and asks for votes. */
    CANDIDATE,
    /** Won the term: the only replica that adds records in it. */
    LEADER
}
