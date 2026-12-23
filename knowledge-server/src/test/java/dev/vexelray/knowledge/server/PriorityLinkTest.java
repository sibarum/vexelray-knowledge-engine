package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Priority transactions and their session (slice 6 plan §1 item 4, §6.8): a session that ends, here with its link, ends
 * one and frees its claims, wherever it was cut, and what a client sends for one while a call of it is on the job pool
 * is handled in its turn.
 */
final class PriorityLinkTest {

    static final TableDef ITEM = TableDef.builder("item").column("n", ColumnType.INT4).notNull().build();
    static final int CUTS = Integer.getInteger("knowledge.priority.cuts", 12);

    @TempDir
    Path dir;

    static void until(java.util.function.BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, what);
            Thread.sleep(2);
        }
    }

    static Outcome alone(ClientEngine e, java.util.function.Consumer<Txn> work) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            work.accept(t);
            return t.commit(CommitOptions.none());
        }
    }

    static int count(ClientEngine e) {
        try (Txn t = e.begin(TxnOptions.snapshot()); var c = t.scan("item")) {
            int n = 0;
            while (c.next()) {
                n++;
            }
            return n;
        }
    }

    /**
     * Cut as it begins, while its inserts are on their way, idle, and as it commits. After each its claims are gone,
     * and its writes are all there if its commit was, and none if it was not.
     */
    @Test
    void aLostLinkEndsItAndFreesItsClaims() throws Exception {
        long seed = Long.getLong("knowledge.cuts.seed", System.nanoTime());
        System.out.println("[priority cuts] seed " + seed);
        Random random = new Random(seed);
        int port = ClientHost.freePort();
        int committed = 0;
        int cutWhileOpen = 0;
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                    "tcp:127.0.0.1:" + port, relay.address(), "--knowledge.session.resume=0s");
            Shard shard = l.server().shard();
            try (ClientEngine e = l.engine()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                Id[] row = new Id[1];
                assertTrue(alone(e, t -> row[0] = t.insert("item", Row.of(0))).committed());
                int rows = 1;
                for (int cut = 0; cut < CUTS; cut++) {
                    int at = cut % 4;
                    until(relay::carrying, "the client is linked before cut " + cut);
                    CompletableFuture<Outcome> outcome = null;
                    CompletableFuture<Void> cutting = null;
                    int wait = random.nextInt(at == 0 ? 3 : 15);
                    Runnable later = () -> {
                        try {
                            Thread.sleep(wait);
                        } catch (InterruptedException x) {
                            Thread.currentThread().interrupt();
                        }
                        relay.cut();
                    };
                    if (at == 0) {
                        cutting = CompletableFuture.runAsync(later);
                    }
                    try (Txn p = begin(e)) {
                        p.update("item", row[0], Row.of(cut));
                        if (at != 0) {
                            assertThrows(WriteRefused.class, () -> shardWrite(shard, row[0]), "it is claimed");
                        }
                        if (at == 1) {
                            cutting = CompletableFuture.runAsync(later);
                        }
                        for (int i = 0; i < 200; i++) {
                            p.insert("item", Row.of(i));
                        }
                        if (at == 2) {
                            p.snapshot();
                            cutWhileOpen++;
                            relay.cut();
                        } else {
                            outcome = p.commitAsync(CommitOptions.none());
                            if (at == 3) {
                                relay.cut();
                            }
                            if (outcome.get(30, TimeUnit.SECONDS).committed()) {
                                committed++;
                                rows += 200;
                            }
                        }
                    } catch (EngineException | java.util.concurrent.ExecutionException x) {
                        assertTrue(String.valueOf(x).contains("link lost") || String.valueOf(x).contains("not applied"),
                                x.toString());
                    }
                    if (cutting != null) {
                        cutting.get(30, TimeUnit.SECONDS);
                    }
                    until(() -> shard.priorities().isEmpty(), "ended after cut " + cut + " at " + at);
                    until(() -> {
                        try {
                            return shardWrite(shard, row[0]).committed();
                        } catch (WriteRefused x) {
                            return false;           // by a begin the cut held back, as begin() says
                        }
                    }, "its claims are gone after cut " + cut + " at " + at);
                    assertEquals(rows, count(e), "all its rows or none, after cut " + cut + " at " + at);
                }
                until(() -> shard.openTransactions() == 0, "nothing is held for a lost session");
            }
        }
        System.out.println("[priority cuts] " + CUTS + " cuts, " + cutWhileOpen + " while idle, " + committed
                + " committed all the same");
    }

    /**
     * Begins one that claims the table, as an application does after a lost link: again while it is refused. A begin on
     * its way as the link was cut is held, and reaches the next session, where it holds its claims until the client,
     * which gave it up, is told of it and abandons it.
     */
    static Txn begin(ClientEngine e) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                return e.begin(TxnOptions.snapshot().withPriority(Claim.table("item")));
            } catch (WriteRefused x) {
                assertTrue(System.nanoTime() < end, "refused for good: " + x);
                Thread.sleep(2);
            }
        }
    }

    /** A write made on the server, whose link is not cut. */
    static Outcome shardWrite(Shard shard, Id row) {
        try (Txn t = shard.begin(TxnOptions.snapshot())) {
            t.update("item", row, Row.of(-1));
            return t.commit(CommitOptions.none());
        }
    }

    /**
     * Inserts sent without waiting, each needing a claim of its own, all arrive in order; one refused among them is
     * named by the next call, and the rest stand.
     */
    @Test
    void whatIsSentWhileACallIsUnderWayIsHandledInItsTurn() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            TableDef unique = TableDef.builder("item").column("n", ColumnType.INT4).notNull().uniqueIndex("item_n", "n")
                    .build();
            assertTrue(e.ddl(Ddl.createTable(unique)).committed());
            try (Txn p = e.begin(TxnOptions.snapshot().withPriority());
                 Txn q = e.begin(TxnOptions.snapshot().withPriority())) {
                q.insert("item", Row.of(100));
                q.snapshot();
                Id last = null;
                for (int i = 0; i < 250; i++) {
                    last = p.insert("item", Row.of(i));             // the one of 100 meets q's
                }
                Id kept = last;
                WriteRefused x = assertThrows(WriteRefused.class, () -> p.get("item", kept));
                assertInstanceOf(Outcome.Claimed.class, x.outcome());
                assertEquals(Row.of(249), p.get("item", kept).orElseThrow(), "sent after the one refused");
                assertEquals(2, e.security().priorities().size());
                assertTrue(p.commit(CommitOptions.none()).committed());
                assertTrue(q.commit(CommitOptions.none()).committed());
            }
            assertEquals(250, count(e));
            // Closed with its inserts still on their way: closing returns once its claims are gone.
            for (int i = 0; i < 20; i++) {
                Txn p = e.begin(TxnOptions.snapshot().withPriority());
                for (int k = 0; k < 50; k++) {
                    p.insert("item", Row.of(5000 + k));
                }
                p.close();
                assertEquals(List.of(), e.security().priorities());
                assertTrue(alone(e, t -> t.delete("item", t.insert("item", Row.of(5000)))).committed());
            }
            assertEquals(0, l.server().shard().openTransactions());
        }
    }

    /** Inserting as it scans, without waiting: each page is read between the writes, never during one. */
    @Test
    void itInsertsAsItScans() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            int rows = 3_000;
            assertTrue(alone(e, t -> {
                for (int i = 0; i < rows; i++) {
                    t.insert("item", Row.of(i));
                }
            }).committed());
            try (Txn p = e.begin(TxnOptions.snapshot().withPriority()); var c = p.scan("item")) {
                java.util.Set<Object> seen = new java.util.HashSet<>();
                while (c.next()) {
                    Integer n = (Integer) c.row().get(0);
                    if (n < rows && seen.add(n)) {
                        p.insert("item", Row.of(rows + n));
                    }
                }
                assertEquals(rows, seen.size());
                assertTrue(p.commit(CommitOptions.none()).committed());
            }
            assertEquals(2 * rows, count(e));
        }
    }
}
