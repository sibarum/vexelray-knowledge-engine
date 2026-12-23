package dev.vexelray.knowledge.raft;

import java.util.List;

/** What a {@link Raft} is told. */
public sealed interface Input {

    /** Time has passed. To be given at {@link Raft#wakeAt()} at the latest; more often does no harm. */
    record Tick() implements Input {
    }

    /** A message has come in, addressed to this replica and from one of its peers: the host has checked both. */
    record Heard(Message message) implements Input {
    }

    /** Records to add to the log, only while {@link Raft#accepts()}. */
    record Propose(List<Item> items) implements Input {

        public Propose {
            items = List.copyOf(items);
        }
    }

    /** One record to add: the host's type and bytes. */
    record Item(int type, byte[] payload) {
    }

    /** Every {@link Output.Write} up to number {@code write} is on disk. */
    record Forced(long write) implements Input {
    }

    /** The host no longer keeps the records up to {@code index}. All of them have been answered as committed. */
    record Dropped(long index) implements Input {
    }

    /**
     * The host has put a copy of a leader's applied state in place of its own state and its whole log: it holds
     * everything up to {@code index}, whose record had {@code term}. To be done only if {@link Raft#wantsCopy} says so,
     * with no step between the two.
     */
    record Copied(long index, long term) implements Input {
    }

    /**
     * Hand the lead to {@code to}, or, if 0, to the follower furthest along. Until it leads, or for one longest election
     * time, {@link Raft#accepts()} is false.
     */
    record HandOver(int to) implements Input {
    }
}
