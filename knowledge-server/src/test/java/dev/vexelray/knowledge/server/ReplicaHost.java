package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.testkit.Hosts;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The suites' shard as three replicas (slice 7 plan W5): each engine a suite opens is that of the one that leads, whose
 * files are the suite's; the other two have files of their own, kept for when the suite opens the shard again. Every
 * commit is on two of them before it is answered. Closing the engine stops all three as an operator would.
 */
public final class ReplicaHost implements Hosts.Host {

    /** The files of replicas 2 and 3, by those of replica 1. */
    private static final Map<FileIO, List<FileIO>> OTHERS = new WeakHashMap<>();

    public ReplicaHost() {
    }

    private static List<FileIO> others(FileIO first) throws IOException {
        synchronized (OTHERS) {
            List<FileIO> others = OTHERS.get(first);
            if (others == null) {
                others = List.of(new FaultyFileIO(), new FaultyFileIO());
                Replicas3.form(first, others);
                OTHERS.put(first, others);
            }
            return others;
        }
    }

    @Override
    public ShardEngine open(FileIO io, ShardSettings settings) throws IOException {
        List<FileIO> others = others(io);
        // A short lease, as each opening waits out the last; and elections so long that no slow moment makes one.
        ShardSettings s = settings.with(new ReplicaSettings(200_000, 8, 1L << 30, 50, 10_000, 20_000, 1_000));
        Replicas3 three = new Replicas3(n -> n == 1 ? io : others.get(n - 2), n -> s);
        try {
            three.launchAll();
            // Well under the time after which one would stand by itself, so that nothing waits for that unseen.
            three.elect(1, 8_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } catch (IOException | RuntimeException | Error e) {
            three.close();
            throw e;
        }
        return new ShardEngine(three.shard(1), new AutoCloseable() {
            private boolean closed;

            @Override
            public synchronized void close() {
                if (closed) {
                    return;
                }
                closed = true;
                long applied = three.shard(1).replication().applied();
                long held = Math.max(three.shard(2).replication().last(), three.shard(3).replication().last());
                boolean led = three.shard(1).leads();
                three.close();
                if (!led || held < applied) {
                    throw new AssertionError("replica 1 applied " + applied + " records and "
                            + (led ? "leads" : "does not lead") + ", and of the others none has more than " + held);
                }
            }
        });
    }
}
