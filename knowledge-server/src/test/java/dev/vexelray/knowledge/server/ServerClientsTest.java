package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.runtime.ShardStatus;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan W3, §2: the production server listens for clients. The server runtime spawns its shard as a child
 * process, the shard's accept end listens at the address given to the server as {@code accept.clients.address}, over
 * UDS or TCP, and a client runtime that the server did not start connects to it, writes, and reads back what it wrote.
 */
final class ServerClientsTest {

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();
    static final Duration WITHIN = Duration.ofSeconds(60);

    @TempDir
    Path dir;

    static String[] launchArgs(Path dir, String at) {
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("--knowledge.dir=" + dir,
                "--accept.clients.address=" + at));
        args.addAll(ClientHost.initAdmin());
        return args.toArray(String[]::new);
    }

    static void aClientReachesTheServer(Path dir, String at) throws Exception {
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).hearing(ShardStatus.TOPIC)
                .launch(launchArgs(dir, at))) {
            assertTrue(server.started(), "the server and its shard started");
            server.await(ShardStatus.TOPIC, s -> s.state().equals(ShardStatus.OPEN), WITHIN);
            ClientRuntimeWiring wiring = new ClientRuntimeWiring();
            Runtimes.Running client = Runtimes.of(wiring).launch("--connect.server.address=" + at);
            assertTrue(client.started(), "the client connected to " + at);
            try (ClientEngine e = ClientEngine.over(wiring, client::stop, ClientHost.credentials(at))) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                Id id;
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    id = t.insert("item", Row.of("over " + at.substring(0, at.indexOf(':'))));
                    Outcome o = t.commit(CommitOptions.none());
                    assertTrue(o.committed(), o.toString());
                }
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    assertEquals(Optional.of(Row.of("over " + at.substring(0, at.indexOf(':')))),
                            t.get("item", id));
                }
            }
            assertEquals(0, server.stop(), "an orderly close, the shard first");
        }
    }

    /** M6, A-11: a server clients must log in to does not start with no role able to; G1: nor in clear beyond loopback. */
    @Test
    void aServerWithNoAdminOrListeningInClearBeyondLoopbackDoesNotStart() {
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).launch("--knowledge.dir=" + dir.resolve("a"),
                "--spawn.shard.in=same", "--accept.clients.address=tcp:127.0.0.1:0")) {
            assertFalse(server.started(), "no admin");
        }
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of("--knowledge.dir=" + dir.resolve("b"),
                "--spawn.shard.in=same", "--accept.clients.address=tcp:0.0.0.0:0"));
        args.addAll(ClientHost.initAdmin());
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).launch(args.toArray(String[]::new))) {
            assertFalse(server.started(), "in clear on every interface");
        }
        try (Runtimes.Running server = Runtimes.of(new ServerWiring()).launch("--knowledge.dir=" + dir.resolve("c"),
                "--spawn.shard.in=same", "--accept.clients.address=" + ClientHost.address("local"))) {
            assertTrue(server.started(), "in-VM, the owner needs no admin");
            assertEquals(0, server.stop());
        }
    }

    @Test
    void aClientReachesAServerListeningOverTcp() throws Exception {
        aClientReachesTheServer(dir, "tcp:127.0.0.1:" + ClientHost.freePort());
    }

    @Test
    void aClientReachesAServerListeningOverUds() throws Exception {
        aClientReachesTheServer(dir, ClientHost.address("uds"));
    }
}
