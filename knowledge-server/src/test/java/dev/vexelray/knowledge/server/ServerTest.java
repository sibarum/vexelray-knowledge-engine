package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.runtime.ShardStatus;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan W4, §6.4: the server runtime spawns the shard-replica runtime, in its own JVM
 * ({@code --spawn.shard.in=same}) and as a child process (the default), and hears the shard's {@link ShardStatus} come
 * up the link. The shard's setting {@code knowledge.dir}, given to the server, reaches the shard. A shard whose recovery
 * fails fails its start, and so the server's (R-8).
 */
final class ServerTest {

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();
    static final Duration WITHIN = Duration.ofSeconds(60);

    @TempDir
    Path dir;

    /** A shard with one committed row, written on LocalDriver: what the server's shard must recover. */
    static Timestamp prepare(Path dir) throws Exception {
        try (ShardEngine e = ShardEngine.open(dir, ShardSettings.defaults(), new LocalDriver())) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                t.insert("item", Row.of("before the server"));
                return ((Outcome.Committed) t.commit(CommitOptions.none())).commitTs();
            }
        }
    }

    static void statusReachesTheServer(Path dir, String placement) throws Exception {
        Timestamp committed = prepare(dir);
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).hearing(ShardStatus.TOPIC)
                .launch("--knowledge.dir=" + dir, "--spawn.shard.in=" + placement)) {
            assertTrue(server.started(), "the server and its shard started");
            ShardStatus open = server.await(ShardStatus.TOPIC, s -> s.state().equals(ShardStatus.OPEN), WITHIN);
            assertEquals("shard", open.shard());
            assertEquals(1, open.generator());
            assertFalse(open.recoveredTo().isBefore(committed),
                    "the shard recovered the row committed before, in the directory the server was given: " + open);
            assertTrue(server.states("shard").contains(LinkState.CONNECTED), server.states("shard").toString());
            assertEquals(0, server.stop(), "an orderly close, the shard first");
        }
    }

    @Test
    void statusReachesTheServerFromAShardInItsJvm() throws Exception {
        statusReachesTheServer(dir, "same");
    }

    @Test
    void statusReachesTheServerFromAShardInAChildProcess() throws Exception {
        statusReachesTheServer(dir, "child");
    }

    static void aFailedRecoveryIsAFailedStart(Path dir, String placement) throws Exception {
        prepare(dir);
        List<Path> logs;
        try (var files = Files.list(dir)) {
            logs = files.filter(p -> p.getFileName().toString().endsWith(".wal")).toList();
        }
        assertFalse(logs.isEmpty(), "the shard keeps a log to damage");
        for (Path log : logs) {
            byte[] bytes = Files.readAllBytes(log);
            for (int i = 0; i < Math.min(16, bytes.length); i++) {
                bytes[i] ^= (byte) 0x5a;                          // the header: a checksum no torn tail explains
            }
            Files.write(log, bytes);
        }
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).hearing(ShardStatus.TOPIC)
                .launch("--knowledge.dir=" + dir, "--spawn.shard.in=" + placement)) {
            assertFalse(server.started(), "the shard's failed recovery failed the server's start");
            int status = server.status(WITHIN);
            System.out.println("[server] shard " + placement + ": a failed recovery, status " + status);
            assertEquals(70, status, "a failed start: R-8");
            assertEquals(List.of(), server.heard(ShardStatus.TOPIC), "no shard came up to say so");
        }
    }

    @Test
    void aFailedRecoveryInItsJvmFailsTheServersStart() throws Exception {
        aFailedRecoveryIsAFailedStart(dir, "same");
    }

    @Test
    void aFailedRecoveryInAChildProcessFailsTheServersStart() throws Exception {
        aFailedRecoveryIsAFailedStart(dir, "child");
    }
}
