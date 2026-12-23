package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.raft.Message;

import java.util.List;

/**
 * What the replicas of a shard say to each other: the replication core's messages, and the pieces of a copy for one that
 * is too far behind for the log (slice 7 plan N-8). Any may be lost, late, repeated or out of order.
 */
public sealed interface PeerMessage {

    /** The replica that sent it. */
    int from();

    /** The replica it is for. */
    int to();

    /** One of the core's. */
    record Core(Message message) implements PeerMessage {
        @Override
        public int from() {
            return message.from();
        }

        @Override
        public int to() {
            return message.to();
        }
    }

    /**
     * A leader offers its store's segments to a follower whose next record it no longer keeps.
     *
     * @param copy  names this copy, unlike any other the leader makes
     * @param index the last record the segments hold
     * @param term  that record's term
     * @param lease the highest lease up to there
     * @param sizes each file's size
     */
    record Offer(int from, int to, long copy, long index, long term, Timestamp lease, List<Long> sizes)
            implements PeerMessage {
        public Offer {
            sizes = List.copyOf(sizes);
        }
    }

    /** The follower asks for the next piece of a copy: file {@code file} from {@code offset} on. */
    record Ask(int from, int to, long copy, int file, long offset) implements PeerMessage {
    }

    /** That piece. */
    record Piece(int from, int to, long copy, int file, long offset, byte[] bytes) implements PeerMessage {
    }
}
