package dev.vexelray.knowledge.txn;

/**
 * What happened to a replica that an operator may want to know of (slice 7 plan §6.8), as a value: the engine logs
 * nothing itself. {@link Shard#replicaEvents()} hands them over. All times are in milliseconds.
 */
public sealed interface ReplicaEvent {

    /**
     * This replica leads, and has served its first batch. The five parts follow each other and add up to the time from
     * the last word of the old leader until reads and commits are served again.
     *
     * @param before    the replica that led before; 0 if this one knew of none since it opened
     * @param why       why that one was given up
     * @param noticing  from the last it was heard until it was given up
     * @param electing  from then until this one was elected
     * @param applying  until everything it inherited was committed and applied
     * @param lease     then until its clock was past the old leader's last lease and {@code max_offset}
     * @param opening   then until its first batch was committed
     */
    record Leads(long term, int before, String why, long noticing, long electing, long applying, long lease,
                 long opening) implements ReplicaEvent {

        public long total() {
            return noticing + electing + applying + lease + opening;
        }
    }

    /** This replica led in {@code term} and does no longer. */
    record Stopped(long term, String why) implements ReplicaEvent {
    }

    /** Another replica leads, and this one follows it. */
    record Follows(int leader, long term) implements ReplicaEvent {
    }

    /**
     * A replica asked for votes in a new term.
     *
     * @param replica which, perhaps this one
     * @param silent  if this one, for how long it had heard no leader; otherwise how long ago this one last did; -1 if
     *                it never has
     */
    record Stood(int replica, long term, long silent) implements ReplicaEvent {
    }

    /**
     * A batch of the leader waited long for its majority.
     *
     * @param by     the replica whose answer made the majority; 0 if it was this one's own disk
     * @param forced how long this one's own disk took
     */
    record SlowBatch(long waited, int by, long forced) implements ReplicaEvent {
    }

    /** A read waited long for the lease to be renewed. */
    record LeaseWait(long waited) implements ReplicaEvent {
    }

    /** A copy of this replica's segments is on its way to {@code to}, which is too far behind for the log. */
    record Copying(int to, long bytes) implements ReplicaEvent {
    }

    /** This replica was sent a copy of the leader's segments, which takes the place of its store. */
    record Copied(int from, long bytes) implements ReplicaEvent {
    }
}
