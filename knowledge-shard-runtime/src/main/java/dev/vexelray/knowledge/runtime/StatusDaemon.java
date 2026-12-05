package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Setting;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Stopping;
import sibarum.atchung.Sender;

/**
 * Sends the shard's {@link ShardStatus} (slice R plan R-8, R-9): {@code OPEN} once the runtime has started, which is
 * after the shard recovered in its provider and every daemon was built; {@code CLOSING} as the runtime stops. Nothing
 * hears it in a shard-replica runtime run alone; a server that spawned it does.
 */
@Daemon(name = "status")
public final class StatusDaemon {

    private final Sender<ShardStatus> status;
    private final String name;
    private final Timestamp recoveredTo;
    private final int generator;

    public StatusDaemon(@Local Shard shard, @Setting(value = "knowledge.shard", def = "shard") String name,
                        Sender<ShardStatus> status) {
        this.status = status;
        this.name = name;
        this.recoveredTo = shard.recoveredTo();
        this.generator = shard.settings().generatorId();
    }

    @Started
    public void open() {
        status.send(status(ShardStatus.OPEN));
    }

    @Stopping
    public void closing() {
        status.send(status(ShardStatus.CLOSING));
    }

    private ShardStatus status(String state) {
        return new ShardStatus(name, recoveredTo.wallMicros(), recoveredTo.logical(), generator, state);
    }
}
