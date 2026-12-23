package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.NotLeader;

/**
 * What only the replica that leads has (slice 7 plan §6.4), made from what every replica has as it takes the lead
 * ({@link Shard#lead}) and dropped as it stops ({@link Shard#follow}): the sequencer, with its timestamp cache and
 * claims, the ID generator, the open priority transactions, and the online builds. A transaction belongs to the leader
 * it began at, and ends with it.
 */
final class Leader {

    final Sequencer sequencer;
    final IdGenerator generator;
    final IndexBuilder builder;
    final Priorities priorities;
    private volatile NotLeader stopped;

    Leader(Shard shard, Sequencer sequencer, IdGenerator generator) {
        this.sequencer = sequencer;
        this.generator = generator;
        this.builder = new IndexBuilder(shard, this);
        this.priorities = new Priorities(shard, this, shard.settings.priority());
    }

    /** @throws NotLeader if it leads no more */
    void check() {
        NotLeader why = stopped;
        if (why != null) {
            throw why;
        }
    }

    /** Ends everything that was open. */
    void stop(String why) {
        stopped = new NotLeader(why, false);
        builder.stop();                 // first, as it waits for the sequencer's answers
        priorities.stop(why);
        generator.stop(stopped);
        sequencer.stop(why);
    }
}
