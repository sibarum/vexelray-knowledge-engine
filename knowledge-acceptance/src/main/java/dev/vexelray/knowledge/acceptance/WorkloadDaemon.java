package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Setting;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Subscribe;
import sibarum.atchung.Sender;

/**
 * Runs the acceptance workload on the shard's engine (slice R plan §6.5, R-2): code that uses the {@code Engine} runs
 * inside the shard-replica runtime, as a daemon of it.
 *
 * <p>{@code workload.part} and {@code workload.phase} say what to run. A phase of {@code things}, {@code entities}
 * or {@code vectors} ({@code 1} to {@code 3}), or {@code kill} with {@code verify}, runs once and sends its
 * {@link WorkloadResult} up. {@code kill} with {@code write} commits the kill test's batches until the process is
 * killed, one batch a delivery, printing {@code acked <n>} after each: the acknowledgement the kill test reads,
 * relayed by the parent.
 */
@Daemon(name = "workload", frame = "1ms", stall = WorkloadDaemon.LONG, busy = WorkloadDaemon.LONG)
public final class WorkloadDaemon {

    /** A phase runs in one delivery: a whole vector run, its index builds waited for, takes seconds. */
    static final String LONG = "5m";

    private final Engine engine;
    private final String part;
    private final String phase;
    private final Sender<Go> go;
    private final Sender<WorkloadResult> result;
    private Workload.Writer writer;

    public WorkloadDaemon(@Local Engine engine,
                          @Setting(value = "workload.part", def = "things") String part,
                          @Setting(value = "workload.phase", def = "1") String phase,
                          Sender<Go> go, Sender<WorkloadResult> result) {
        this.engine = engine;
        this.part = part;
        this.phase = phase;
        this.go = go;
        this.result = result;
    }

    @Started
    public void started() {
        go.send(new Go(part));
    }

    @Subscribe
    public void go(Go go) {
        try {
            if (part.equals("kill") && phase.equals("write")) {
                if (writer == null) {
                    writer = new Workload.Writer(engine);
                }
                System.out.println("acked " + writer.batch());
                System.out.flush();
                this.go.send(go);
                return;
            }
            int n = part.equals("kill") ? 0 : Integer.parseInt(phase);
            result.send(new WorkloadResult(part, phase, true, Workload.phase(engine, part, n)));
        } catch (RuntimeException e) {
            result.send(new WorkloadResult(part, phase, false, e.toString()));
        }
    }
}
