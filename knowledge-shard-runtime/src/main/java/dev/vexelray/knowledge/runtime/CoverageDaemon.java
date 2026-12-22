package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import sibarum.atchung.Sender;

/**
 * The coverage step's daemon (slice 6 plan §6.4): follows the commits for each asynchronous embedding version, to know
 * which entities lack their current vector. A bounded batch per call, woken by the commits; nothing in it is due by time.
 *
 * <p>Its frame is a millisecond, as {@link Feeds}' is: a transaction that waits for a coverage, and an embedder that waits
 * for work, each wait for a step, and the default frame would add 33 ms.
 */
@Daemon(name = Step.COVERAGE, frame = "1ms")
public final class CoverageDaemon extends StepDaemon {

    public CoverageDaemon(@Local Shard shard, Sender<Wake> again) {
        super(shard, Step.COVERAGE, again);
    }

    @Subscribe(key = Step.COVERAGE)
    public void wake(Wake wake) {
        step();
    }
}
