package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.acceptance.WorkloadResult;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.core.Host;

/**
 * Ends the acceptance server with its workload's result (slice R plan §6.5): it prints {@code ok <part> <phase> <found>}
 * and closes the server with status 0, which closes the shard first, or prints {@code failed: ...} and closes it with
 * status 1. The kill test's writer sends no result: it runs until killed.
 */
@Daemon(name = "conductor")
public final class Conductor {

    private final Host host;

    public Conductor(@Local Host host) {
        this.host = host;
    }

    @Subscribe
    public void result(WorkloadResult result) {
        if (result.ok()) {
            System.out.println("ok " + result.part() + " " + result.phase() + " " + result.text());
            System.out.flush();
            host.stop();
        } else {
            System.out.println("failed: " + result.part() + " " + result.phase() + ": " + result.text());
            System.out.flush();
            host.stop(1, "the workload failed");
        }
    }
}
