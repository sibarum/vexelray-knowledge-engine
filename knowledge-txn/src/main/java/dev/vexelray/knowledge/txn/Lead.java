package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogPosition;

import java.io.IOException;
import java.util.List;

/**
 * One term's lead, as the sequencer uses it: where it appends its records, and up to where they are committed. Once the
 * term is over it takes no more, and {@link #committed} stays where it was, whatever the next leader commits.
 */
interface Lead {

    /** What a leader appends. */
    sealed interface Record {
    }

    record Commit(CommitRecord commit) implements Record {
    }

    record Lease(LeaseRecord lease) implements Record {
    }

    /** This replica's number. */
    int self();

    /**
     * Appends {@code records} to the log and forces it here. The others are sent them first.
     *
     * @return where each is. They are committed once {@link #committed} reaches {@link #last}
     * @throws dev.vexelray.knowledge.api.NotLeader if the lead is over, and nothing was appended
     */
    List<LogPosition> append(List<Record> records) throws IOException;

    /** The index of the last record it appended, or found in the log. */
    long last();

    /** Up to where its records are committed, and on this replica's disk. */
    long committed();
}
