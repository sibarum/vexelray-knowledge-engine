package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import sibarum.atchung.Sender;

/** The flusher's daemon: writes a frozen memtable out as a segment, one per call. */
@Daemon(name = Step.FLUSHER)
public final class FlusherDaemon extends StepDaemon {

    public FlusherDaemon(@Local Shard shard, Sender<Wake> again) {
        super(shard, Step.FLUSHER, again);
    }

    @Subscribe(key = Step.FLUSHER)
    public void wake(Wake wake) {
        step();
    }
}
