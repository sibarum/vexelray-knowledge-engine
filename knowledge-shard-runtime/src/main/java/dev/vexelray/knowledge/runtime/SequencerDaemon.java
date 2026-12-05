package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import sibarum.atchung.Sender;

/**
 * The sequencer's daemon: batches the commits handed in, forces the log once per batch and publishes them (slice R plan
 * R-6). A commit that arrives while it works waits for its next frame, so its frame is short where the other daemons
 * keep the runtime's; the value is the one W2's latency measurement chose, recorded in the plan.
 */
@Daemon(name = Step.SEQUENCER, frame = SequencerDaemon.FRAME)
public final class SequencerDaemon extends StepDaemon {

    /**
     * The sequencer's frame (R-6), chosen by W2's measurement against {@code LocalDriver}: at 1 ms a storm reached 73%
     * to 93% of its throughput, since every forced batch was followed by a millisecond of nothing; at 100 µs it
     * reached 92% to 120%, and a lone commit's median was within 0.1 ms. Not back to back: a step that reports more work
     * wakes its own daemon, and the runtime refuses that loop unpaced (Q20).
     */
    public static final String FRAME = "100us";

    public SequencerDaemon(@Local Shard shard, Sender<Wake> again) {
        super(shard, Step.SEQUENCER, again);
    }

    @Subscribe(key = Step.SEQUENCER)
    public void wake(Wake wake) {
        step();
    }
}
