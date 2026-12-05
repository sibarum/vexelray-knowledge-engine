package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.runtime.core.Timer;
import sibarum.atchung.Sender;

import java.time.Duration;

/**
 * A step daemon whose work is due by time as well as by work queued (slice R plan R-7): the timer sends it its own
 * wake every period, from its start to its stop, besides the shard's wakes. The timer runs nothing but the publish, so
 * the call is still on this daemon's thread, and a tick that finds no work costs one call.
 */
public abstract class TickingDaemon extends StepDaemon {

    private final Timer timer;
    private final Duration every;
    private Timer.Scheduled tick;

    protected TickingDaemon(Shard shard, String name, Sender<Wake> again, Timer timer, String every) {
        super(shard, name, again);
        this.timer = timer;
        this.every = Durations.parse(every);
    }

    /** How often the timer wakes this step. */
    public final Duration every() {
        return every;
    }

    @Override
    protected final void starting() {
        tick = timer.every(every, Wake.TOPIC, self());
    }

    @Override
    protected final void ending() {
        if (tick != null) {
            tick.cancel();
        }
    }
}
