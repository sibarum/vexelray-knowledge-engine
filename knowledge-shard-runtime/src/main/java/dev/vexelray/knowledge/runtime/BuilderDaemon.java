package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import sibarum.atchung.Sender;

/** The index builder's daemon: backfills and finishes online index builds, a bounded batch per call. */
@Daemon(name = Step.BUILDER)
public final class BuilderDaemon extends StepDaemon {

    public BuilderDaemon(@Local Shard shard, Sender<Wake> again) {
        super(shard, Step.BUILDER, again);
    }

    @Subscribe(key = Step.BUILDER)
    public void wake(Wake wake) {
        step();
    }
}
