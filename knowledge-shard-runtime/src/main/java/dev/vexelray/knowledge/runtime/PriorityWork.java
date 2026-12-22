package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Txn;

import java.util.function.Supplier;

/**
 * One call of a priority transaction, its begin or a write, handed by {@link Sessions} to {@link PriorityJob} and back
 * (slice 6 plan §6.8). Each side touches it only while it has it: the message that carries it orders the two, as
 * {@code knowledge-vouch} says of a transaction.
 */
public final class PriorityWork {

    private final Supplier<Txn> begin;
    private final Supplier<Record> write;
    private Txn txn;
    private Record reply;

    private PriorityWork(Supplier<Txn> begin, Txn txn, Supplier<Record> write) {
        this.begin = begin;
        this.txn = txn;
        this.write = write;
    }

    /** The begin of one: {@code begin} makes the transaction, and {@code reply} says so. */
    static PriorityWork begin(Supplier<Txn> begin, java.util.function.Function<Txn, Record> reply) {
        PriorityWork[] self = new PriorityWork[1];
        self[0] = new PriorityWork(begin, null, () -> reply.apply(self[0].txn));
        return self[0];
    }

    /** A write in {@code txn}. */
    static PriorityWork write(Txn txn, Supplier<Record> write) {
        return new PriorityWork(null, txn, write);
    }

    /** Runs it. What it throws is for the caller to answer; a transaction begun stays in {@link #txn}. */
    void run() {
        if (begin != null) {
            txn = begin.get();
        }
        reply = write.get();
    }

    /** The transaction, or {@code null} for a begin that was refused. */
    Txn txn() {
        return txn;
    }

    boolean begins() {
        return begin != null;
    }

    Record reply() {
        return reply;
    }

    void refused(Record refusal) {
        reply = refusal;
    }
}
