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
 * The compactor's daemon: merges segments and collects versions below the GC horizon. A flush that writes a segment
 * wakes it; so does the timer every {@code knowledge.compact.every} (R-7), since the horizon moves with time, not with
 * writes. A merge can run for seconds, so it says so to the watchdog (G1): its step is bounded by the store's config,
 * as it was on {@code LocalDriver}.
 */
@Daemon(name = Step.COMPACTOR, stall = CompactorDaemon.LONG, busy = CompactorDaemon.LONG)
public final class CompactorDaemon extends TickingDaemon {

    /** How long one call, or work found waiting at every frame, may last before the watchdog reports it (G1). */
    public static final String LONG = "5m";

    public CompactorDaemon(@Local Shard shard, Sender<Wake> again, @Local Timer timer,
                           @Setting(value = "knowledge.compact.every", def = "10s") String every) {
        super(shard, Step.COMPACTOR, again, timer, every);
    }

    @Subscribe(key = Step.COMPACTOR)
    public void wake(Wake wake) {
        step();
    }
}
