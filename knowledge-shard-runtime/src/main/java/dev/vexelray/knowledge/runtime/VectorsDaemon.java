package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Setting;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.core.Timer;
import sibarum.atchung.Sender;

/**
 * The vector step's daemon (slice 4 plan §7.6): keeps the HNSW indexes current with the commits and checkpoints them.
 * A commit's vector changes wake it; so does the timer every {@code knowledge.vectors.every}, for a checkpoint due by
 * age (R-7). A whole build or rebuild runs in one call, so it says so to the watchdog, as the compactor does (G1).
 */
@Daemon(name = Step.VECTORS, stall = CompactorDaemon.LONG, busy = CompactorDaemon.LONG)
public final class VectorsDaemon extends TickingDaemon {

    public VectorsDaemon(@Local Shard shard, Sender<Wake> again, @Local Timer timer,
                         @Setting(value = "knowledge.vectors.every", def = "10s") String every) {
        super(shard, Step.VECTORS, again, timer, every);
    }

    @Subscribe(key = Step.VECTORS)
    public void wake(Wake wake) {
        step();
    }
}
