package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.raft.Ballot;
import dev.vexelray.knowledge.raft.Entry;
import dev.vexelray.knowledge.raft.Input;
import dev.vexelray.knowledge.raft.Output;
import dev.vexelray.knowledge.raft.Raft;
import dev.vexelray.knowledge.raft.Settings;
import dev.vexelray.knowledge.raft.Terms;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.storage.store.Vote;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * One replica of the shard: its store's log, and the replication core that says what of the log is committed (slice 7
 * plan §6.2, §6.4). It does what the core's {@link Output} asks, in its order. A record is applied only once
 * {@link #committed} has reached it.
 *
 * <p>Until W4 there is one replica, which is a majority of one: it elects itself as it opens, and what it has forced is
 * committed. It takes the same way as several, with nobody to send to.
 *
 * <p>One thread {@link #append}s, the sequencer's step; any may ask what is committed.
 */
class Replica {

    /** What a leader appends. */
    sealed interface Record {
    }

    record Commit(CommitRecord commit) implements Record {
    }

    record Lease(LeaseRecord lease) implements Record {
    }

    private static final int SELF = 1;

    private final VersionStore store;
    private final Raft raft;
    private volatile long committed;

    /** The only replica of the shard in {@code store}, which leads when this returns, in a term of its own. */
    Replica(VersionStore store) throws IOException {
        this.store = store;
        Vote vote = store.vote();
        long last = store.recovered().nextIndex() - 1;
        // Everything in its log is committed, and the store has applied it.
        this.raft = new Raft(SELF, List.of(SELF), Settings.DEFAULT, new Ballot(vote.term(), vote.to()),
                new Terms(last, last == 0 ? 0 : store.recovered().lastTerm()), last, (from, to, bytes) -> {
                    throw new IllegalStateException("there is nobody to send records to");
                }, 0, 0);
        take(raft.step(0, new Input.Tick()), new ArrayList<>());
        if (!raft.accepts()) {
            throw new IllegalStateException("the only replica does not lead");
        }
    }

    /** This replica's number. */
    int self() {
        return SELF;
    }

    /** The term it leads in. */
    long term() {
        return raft.term();
    }

    /**
     * Appends {@code records} to the log and forces it.
     *
     * @return where each is. They are committed once {@link #committed} reaches {@link #last}
     */
    List<LogPosition> append(List<Record> records) throws IOException {
        List<Input.Item> items = new ArrayList<>(records.size());
        for (Record r : records) {
            items.add(switch (r) {
                case Commit(CommitRecord c) -> new Input.Item(LogFormat.COMMIT, c.encode());
                case Lease(LeaseRecord l) -> new Input.Item(LogFormat.LEASE, l.encode());
            });
        }
        List<LogPosition> at = new ArrayList<>(records.size());
        Output out = raft.step(0, new Input.Propose(items));
        take(out, at);
        store.force();
        take(raft.step(0, new Input.Forced(out.write().number())), at);
        return at;
    }

    /** The index of the last record appended. */
    long last() {
        return raft.last();
    }

    /** Up to where the log is committed, and on this replica's disk. */
    long committed() {
        return committed;
    }

    /** Does what a step asks: the vote first, on disk when this returns; then the records, whose positions it adds. */
    private void take(Output out, List<LogPosition> at) throws IOException {
        if (out.ballot() != null) {
            store.vote(new Vote(out.ballot().term(), out.ballot().to()));
        }
        if (!out.messages().isEmpty()) {
            throw new IllegalStateException("the only replica has messages to send: " + out.messages());
        }
        if (out.write() != null) {
            for (Entry e : out.write().entries()) {
                at.add(store.append(e.index(), e.term(), e.type(), e.payload()));
            }
        }
        committed = out.committed();
    }
}
