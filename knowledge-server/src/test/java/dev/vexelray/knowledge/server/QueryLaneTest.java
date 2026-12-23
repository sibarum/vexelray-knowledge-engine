package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5's G7: a query runs on the runtime's job pool, not on the {@code Sessions} thread, so a long one in one session
 * holds up no other. One client runs a join of {@link #ROWS} rows with itself, every pair, filtered to none; another, meanwhile,
 * reads rows one at a time, each in a transaction of its own, and each answered long before the query is.
 */
final class QueryLaneTest {

    static final int ROWS = Integer.getInteger("knowledge.lane.rows", 4_000);

    static final TableDef ITEM = TableDef.builder("item")
            .column("n", ColumnType.INT4).notNull()
            .column("k", ColumnType.INT4).notNull()
            .build();

    @TempDir
    Path dir;

    /** Every pair of rows, joined on k, which all share, then those whose n add up to -1: none. */
    static Rel everyPair() {
        Expr sum = new Expr.Arith(Expr.ArithOp.ADD, new Expr.Col("a", "n"), new Expr.Col("b", "n"));
        Rel pairs = new Rel.Join(Rel.JoinKind.INNER, new Rel.Scan("item", "a"), new Rel.Scan("item", "b"),
                new Expr.Cmp(Expr.CmpOp.EQ, new Expr.Col("a", "k"), new Expr.Col("b", "k")));
        return new Rel.Filter(pairs, new Expr.Cmp(Expr.CmpOp.EQ, sum, new Expr.Lit(ColumnType.INT4, -1)));
    }

    @Test
    void aLongQueryHoldsUpNoOtherSession() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked linked = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        ClientRuntimeWiring other = new ClientRuntimeWiring();
        Runtimes.Running running = Runtimes.of(other).launch("--connect.server.address=" + at);
        assertTrue(running.started());
        try (ClientEngine a = linked.engine();
             ClientEngine b = ClientEngine.over(other, () -> assertEquals(0, running.stop()))) {
            assertTrue(a.ddl(Ddl.createTable(ITEM)).committed());
            List<Id> ids = new ArrayList<>();
            try (Txn t = a.begin(TxnOptions.snapshot())) {
                for (int n = 0; n < ROWS; n++) {
                    ids.add(t.insert("item", Row.of(n, 0)));
                }
                assertTrue(t.commit(CommitOptions.none()).committed());
            }

            long start = System.nanoTime();
            CompletableFuture<Long> query = CompletableFuture.supplyAsync(() -> {
                try (Txn t = a.begin(TxnOptions.snapshot())) {
                    QueryResult r = t.query(everyPair());
                    assertEquals(0, r.rows().size());
                }
                return System.nanoTime();
            });
            Thread.sleep(100);                      // the query is on the job pool by now
            long slowest = 0;
            long lastRead = 0;
            int reads = 0;
            while (!query.isDone() || reads == 0) {
                long before = System.nanoTime();
                try (Txn t = b.begin(TxnOptions.snapshot())) {
                    assertTrue(t.get("item", ids.get(reads % ids.size())).isPresent());
                }
                lastRead = System.nanoTime();
                slowest = Math.max(slowest, lastRead - before);
                reads++;
            }
            long done = query.get();
            double queryMs = (done - start) / 1e6;
            System.out.printf("[lanes] a join of %,d rows with itself took %.0f ms; meanwhile another session read %d"
                    + " rows, the slowest in %.2f ms%n", ROWS, queryMs, reads, slowest / 1e6);
            assertTrue(queryMs > 500, "the query is long enough to show anything: " + queryMs + " ms");
            assertTrue(reads > 10, "the other session was answered while the query ran: " + reads + " reads");
            assertTrue(slowest / 1e6 < queryMs / 4, "no read waited for the query: the slowest took "
                    + slowest / 1e6 + " ms of the query's " + queryMs);
        }
    }

    @Test
    void aSessionLostWhileItsQueryRunsHasItsTransactionClosedWhenTheQueryEnds() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked linked = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at,
                "--knowledge.session.resume=0s");           // or it would be kept for its client for 30 s
        ClientRuntimeWiring other = new ClientRuntimeWiring();
        Runtimes.Running running = Runtimes.of(other).launch("--connect.server.address=" + at);
        assertTrue(running.started());
        try (ClientEngine a = linked.engine()) {
            assertTrue(a.ddl(Ddl.createTable(ITEM)).committed());
            try (Txn t = a.begin(TxnOptions.snapshot())) {
                for (int n = 0; n < ROWS; n++) {
                    t.insert("item", Row.of(n, 0));
                }
                assertTrue(t.commit(CommitOptions.none()).committed());
            }
            ClientEngine b = ClientEngine.over(other, () -> { });
            CompletableFuture<Void> query = CompletableFuture.runAsync(() -> {
                try (Txn t = b.begin(TxnOptions.snapshot())) {
                    t.query(everyPair());
                } catch (RuntimeException expected) {
                    // the link went from under it
                }
            });
            long until = System.nanoTime() + 10_000_000_000L;
            while (linked.server().shard().openTransactions() == 0 && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            Thread.sleep(200);                      // the query is on the job pool by now
            assertEquals(0, running.stop(), "the client that asked is gone, its session with it");
            query.get();
            assertEquals(1, linked.server().shard().openTransactions(), "held by the query still running");
            until = System.nanoTime() + 30_000_000_000L;
            while (linked.server().shard().openTransactions() > 0 && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertEquals(0, linked.server().shard().openTransactions(), "closed when the query ended");
        }
    }
}
