package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientLink;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Slice 5 plan §1 item 4, for interactive transactions (W3, C-6), with a server that ends each session with its link
 * ({@code knowledge.session.resume=0s}; {@link ResumeTest} has the others): a client's link to its server is cut ten times, at
 * random points, under transactions from several threads at once, through a {@link Relay} on loopback TCP. The client
 * reconnects as a new session each time, and settles every commit whose outcome a cut took by its idempotency key.
 *
 * <p>Each transaction writes {@link #PARTS} rows under its own number. Afterwards, through the same client:
 * <ul>
 *   <li>every number has all its rows or none: nothing is half-there, and nothing twice;</li>
 *   <li>every commit acknowledged as committed, the first time or by a settle, has its rows;</li>
 *   <li>every one refused, settled as not applied, or lost with its session before its commit has none;</li>
 *   <li>the server holds no transaction open: each cut session's were released.</li>
 * </ul>
 */
final class LostLinkTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4).notNull()
            .column("part", ColumnType.INT4).notNull()
            .build();

    static final int PARTS = 3;
    static final int WORKERS = 8;
    static final int CUTS = Integer.getInteger("knowledge.cuts", 10);
    static final long SEED = Long.getLong("knowledge.cuts.seed", System.nanoTime());

    @TempDir
    Path dir;

    /** How a transaction ended, as its caller saw it. */
    enum Fate {
        COMMITTED, REFUSED, NOT_APPLIED, LOST, UNKNOWN
    }

    static Fate fate(EngineException e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("not applied")) {
            return Fate.NOT_APPLIED;
        }
        // A lost link may be met first by an insert, whose answer the next call waits for and names (C-11).
        if (m.contains("link lost") && !m.contains("unknown")) {
            return Fate.LOST;
        }
        return Fate.UNKNOWN;
    }

    @Test
    void aCutLinkLosesNothingAndAppliesEveryCommitOnce() throws Exception {
        System.out.println("[lost links] seed " + SEED);
        Random random = new Random(SEED);
        int port = ClientHost.freePort();
        Map<Integer, Fate> fates = new ConcurrentHashMap<>();
        Map<Integer, String> unknown = new ConcurrentHashMap<>();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                    "tcp:127.0.0.1:" + port, relay.address(), "--knowledge.session.resume=0s");
            try (ClientEngine e = l.engine()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                AtomicInteger next = new AtomicInteger();
                AtomicBoolean stop = new AtomicBoolean();
                List<Thread> workers = new ArrayList<>();
                for (int w = 0; w < WORKERS; w++) {
                    workers.add(Thread.ofPlatform().name("worker-" + w).start(() -> {
                        while (!stop.get()) {
                            int n = next.incrementAndGet();
                            try (Txn t = e.begin(TxnOptions.snapshot())) {
                                for (int p = 0; p < PARTS; p++) {
                                    t.insert("item", Row.of("n" + n + "p" + p, n, p));
                                }
                                Outcome o = t.commit(CommitOptions.none());
                                fates.put(n, o.committed() ? Fate.COMMITTED : Fate.REFUSED);
                            } catch (EngineException x) {
                                Fate f = fate(x);
                                fates.put(n, f);
                                if (f == Fate.UNKNOWN) {
                                    unknown.put(n, String.valueOf(x.getMessage()));
                                }
                            }
                        }
                    }));
                }
                for (int cut = 0; cut < CUTS; cut++) {
                    int before = fates.size();
                    long until = System.nanoTime() + 30_000_000_000L;
                    while ((!relay.carrying() || relay.accepted() <= cut || fates.size() < before + WORKERS)
                            && System.nanoTime() < until) {
                        Thread.sleep(1);
                    }
                    assertTrue(relay.accepted() > cut, "the client came back after cut " + cut);
                    Thread.sleep(10 + random.nextInt(150));
                    relay.cut();
                }
                long until = System.nanoTime() + 30_000_000_000L;
                int before = fates.size();
                while ((relay.accepted() <= CUTS || fates.size() < before + 10 * WORKERS)
                        && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                stop.set(true);
                for (Thread w : workers) {
                    w.join(120_000);
                }

                Map<Integer, Integer> rows = new TreeMap<>();
                try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("item")) {
                    while (c.next()) {
                        rows.merge((Integer) c.row().get(1), 1, Integer::sum);
                    }
                }
                Map<Fate, Integer> counts = new TreeMap<>();
                fates.values().forEach(f -> counts.merge(f, 1, Integer::sum));
                ClientLink link = e.link();
                System.out.println("[lost links] " + CUTS + " cuts, " + relay.accepted() + " connections, "
                        + fates.size() + " transactions: " + counts + "; " + link.settles() + " commits settled, "
                        + link.settledDecided() + " decided before the cut, " + link.settledNotApplied()
                        + " not applied");

                for (Map.Entry<Integer, Integer> r : rows.entrySet()) {
                    assertEquals(PARTS, r.getValue(), "transaction " + r.getKey() + " is whole and once, as "
                            + fates.get(r.getKey()));
                }
                for (Map.Entry<Integer, Fate> f : fates.entrySet()) {
                    int found = rows.getOrDefault(f.getKey(), 0);
                    switch (f.getValue()) {
                        case COMMITTED -> assertEquals(PARTS, found, "acknowledged " + f.getKey());
                        case REFUSED, NOT_APPLIED, LOST -> assertEquals(0, found, f.getValue() + " " + f.getKey());
                        case UNKNOWN -> fail("transaction " + f.getKey() + " ended unknown: "
                                + unknown.get(f.getKey()));
                    }
                }
                assertEquals(fates.size(), next.get(), "every transaction begun has a fate");
                assertEquals(CUTS + 1, relay.accepted(), "a new session after each cut");
                assertTrue(counts.getOrDefault(Fate.COMMITTED, 0) > 0, "some committed");
                assertTrue(link.settles() > 0, "a cut caught a commit on its way at least once");
                assertTrue(link.settledDecided() + link.settledNotApplied() > 0, "a settle was answered");

                until = System.nanoTime() + 10_000_000_000L;
                while (l.server().shard().openTransactions() > 0 && System.nanoTime() < until) {
                    Thread.sleep(5);
                }
                assertEquals(0, l.server().shard().openTransactions(), "the cut sessions' transactions released");
            }
        }
    }
}
