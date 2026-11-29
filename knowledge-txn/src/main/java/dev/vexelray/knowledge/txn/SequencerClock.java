package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.time.Hlc;

/**
 * The clock as the sequencer uses it. In the engine it is the shard's {@link Hlc}; the differential tests put the
 * Lean model's natural-number clock behind it ({@code proofs/KnowledgeProofs/Model.lean}), so the same sequencer code
 * is run against the model.
 */
public interface SequencerClock {

    /** The clock now, for a batch's deadline and idempotency checks: the model's {@code s.clock}. */
    Timestamp now();

    /** The clock without moving it: a read at or below this needs no wait for the clock. */
    Timestamp current();

    /** A fresh timestamp above every one issued: the model's {@code clock + 1}. */
    Timestamp tick();

    /** The least timestamp above {@code t}: the model's {@code t + 1}. */
    Timestamp above(Timestamp t);

    /**
     * Moves the clock to at least {@code t}.
     *
     * @throws dev.vexelray.knowledge.time.ClockOffsetException if {@code t} is beyond what the clock may take
     */
    void raise(Timestamp t);

    /** The shard's HLC. */
    static SequencerClock of(Hlc hlc) {
        return new SequencerClock() {
            @Override
            public Timestamp now() {
                return hlc.now();
            }

            @Override
            public Timestamp current() {
                return hlc.current();
            }

            @Override
            public Timestamp tick() {
                return hlc.now();
            }

            @Override
            public Timestamp above(Timestamp t) {
                return t.next();
            }

            @Override
            public void raise(Timestamp t) {
                if (t.isAfter(hlc.current())) {
                    hlc.observe(t);
                }
            }
        };
    }
}
