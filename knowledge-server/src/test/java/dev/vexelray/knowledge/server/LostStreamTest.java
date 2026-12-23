package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Change;
import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientLink;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Slice 5 plan §1 item 4, for streamed micro-commits (W4, C-6, C-10): a client streaming micro-commits from several
 * threads has its link cut ten times, at random points, through a {@link Relay} on loopback TCP. The client reconnects
 * as a new session each time, and sends again, whole and under the same key, every micro-commit that had no outcome.
 *
 * <p>Each micro-commit writes {@link #PARTS} new rows under its own number. Afterwards, through the same client:
 * <ul>
 *   <li>every micro-commit has an outcome: none is lost, and none is unknown;</li>
 *   <li>every number has all its rows or none: nothing is half-there, and nothing twice;</li>
 *   <li>every one committed has its rows, and every one refused has none;</li>
 *   <li>the server holds no transaction open;</li>
 *   <li>a changefeed of the table, read throughout, taken up again after each cut, gave every micro-commit that
 *       committed, once, in commit order, with its rows (slice 5 plan §1 item 5, a feed dropped and resumed).</li>
 * </ul>
 */
final class LostStreamTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4).notNull()
            .column("part", ColumnType.INT4).notNull()
            .build();

    static final int PARTS = 3;
    static final int SENDERS = 4;
    static final int CUTS = Integer.getInteger("knowledge.cuts", 10);
    static final long SEED = Long.getLong("knowledge.cuts.seed", System.nanoTime());

    @TempDir
    Path dir;

    /** How a micro-commit ended, as its sender saw it. */
    enum Fate {
        COMMITTED, REFUSED, FAILED
    }

    @Test
    void aCutStreamGoesOnInItsSession() throws Exception {
        aCutStreamLosesNothingAndAppliesEveryCommitOnce(true);
    }

    @Test
    void aStreamWhoseSessionEndsWithItsLinkIsSentAgain() throws Exception {
        aCutStreamLosesNothingAndAppliesEveryCommitOnce(false);
    }

    private void aCutStreamLosesNothingAndAppliesEveryCommitOnce(boolean kept) throws Exception {
        System.out.println("[lost streams] seed " + SEED);
        Random random = new Random(SEED);
        int port = ClientHost.freePort();
        Map<Integer, Fate> fates = new ConcurrentHashMap<>();
        Map<Integer, String> failed = new ConcurrentHashMap<>();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                    "tcp:127.0.0.1:" + port, relay.address(), "--knowledge.session.resume=" + (kept ? "30s" : "0s"));
            try (ClientEngine e = l.engine(); CommitStream stream = e.stream()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                AtomicInteger next = new AtomicInteger();
                AtomicBoolean stop = new AtomicBoolean();
                Map<Integer, Timestamp> stamps = new ConcurrentHashMap<>();
                Changefeed feed = e.feed(FeedOptions.now().tables("item"));
                List<FeedEvent.Commit> fed = new CopyOnWriteArrayList<>();
                AtomicBoolean reading = new AtomicBoolean(true);
                Thread reader = Thread.ofPlatform().name("feed-reader").start(() -> {
                    while (reading.get()) {
                        if (feed.poll(Duration.ofMillis(20)) instanceof FeedEvent.Commit c) {
                            fed.add(c);
                        }
                    }
                });
                List<Thread> senders = new ArrayList<>();
                for (int s = 0; s < SENDERS; s++) {
                    senders.add(Thread.ofPlatform().name("sender-" + s).start(() -> {
                        while (!stop.get()) {
                            int n = next.incrementAndGet();
                            List<Write> writes = new ArrayList<>();
                            for (int p = 0; p < PARTS; p++) {
                                writes.add(Write.put("item", stream.newId("item"), Row.of("n" + n + "p" + p, n, p)));
                            }
                            stream.send(writes).whenComplete((o, x) -> {
                                if (x != null) {
                                    fates.put(n, Fate.FAILED);
                                    failed.put(n, String.valueOf(x));
                                } else {
                                    if (o instanceof Outcome.Committed c) {
                                        stamps.put(n, c.commitTs());
                                    }
                                    fates.put(n, o.committed() ? Fate.COMMITTED : Fate.REFUSED);
                                }
                            });
                        }
                    }));
                }
                for (int cut = 0; cut < CUTS; cut++) {
                    int before = fates.size();
                    long until = System.nanoTime() + 30_000_000_000L;
                    while ((!relay.carrying() || relay.accepted() <= cut || fates.size() < before + 100)
                            && System.nanoTime() < until) {
                        Thread.sleep(1);
                    }
                    assertTrue(relay.accepted() > cut, "the client came back after cut " + cut);
                    Thread.sleep(5 + random.nextInt(100));
                    relay.cut();
                }
                long until = System.nanoTime() + 30_000_000_000L;
                int before = fates.size();
                while ((relay.accepted() <= CUTS || fates.size() < before + 1_000) && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                stop.set(true);
                for (Thread s : senders) {
                    s.join(120_000);
                }
                until = System.nanoTime() + 120_000_000_000L;
                while ((stream.inFlight() > 0 || fates.size() < next.get()) && System.nanoTime() < until) {
                    Thread.sleep(5);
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
                System.out.println("[lost streams] " + CUTS + " cuts, " + relay.accepted() + " connections, "
                        + fates.size() + " micro-commits: " + counts + "; " + link.resends() + " sent again, "
                        + link.resentDecided() + " of them decided before the cut");

                assertEquals(next.get(), fates.size(), "every micro-commit sent has an outcome");
                for (Map.Entry<Integer, Integer> r : rows.entrySet()) {
                    assertEquals(PARTS, r.getValue(), "micro-commit " + r.getKey() + " is whole and once, as "
                            + fates.get(r.getKey()));
                }
                for (Map.Entry<Integer, Fate> f : fates.entrySet()) {
                    int found = rows.getOrDefault(f.getKey(), 0);
                    switch (f.getValue()) {
                        case COMMITTED -> assertEquals(PARTS, found, "acknowledged " + f.getKey());
                        case REFUSED -> assertEquals(0, found, "refused " + f.getKey());
                        case FAILED -> fail("micro-commit " + f.getKey() + " failed: " + failed.get(f.getKey()));
                    }
                }
                // The feed: read until it has passed the last commit, then held against what committed.
                Timestamp last = stamps.values().stream().max(Timestamp::compareTo).orElseThrow();
                until = System.nanoTime() + 60_000_000_000L;
                while (feed.position().compareTo(last) < 0 && System.nanoTime() < until) {
                    Thread.sleep(5);
                }
                reading.set(false);
                reader.join(10_000);
                feed.close();
                System.out.println("[lost streams] the feed gave " + fed.size() + " commits, subscribing again "
                        + link.resubscribed() + " times");
                Map<Timestamp, Integer> committed = new TreeMap<>();
                stamps.forEach((n, ts) -> committed.put(ts, n));
                List<Timestamp> given = fed.stream().map(FeedEvent.Commit::commitTs).toList();
                assertEquals(List.copyOf(committed.keySet()), given, "the feed gave every commit once, in order");
                for (FeedEvent.Commit c : fed) {
                    int n = committed.get(c.commitTs());
                    assertEquals(PARTS, c.changes().size(), "micro-commit " + n + "'s rows together");
                    for (Change ch : c.changes()) {
                        assertEquals(n, ch.row().get(1), "micro-commit " + n + "'s own rows");
                    }
                }
                assertTrue(link.resubscribed() >= CUTS, "the feed was taken up again after each cut");
                assertEquals(CUTS + 1, relay.accepted(), "a new session after each cut");
                assertTrue(counts.getOrDefault(Fate.COMMITTED, 0) > 0, "some committed");
                if (kept) {
                    assertEquals(CUTS, link.resumed(), "its session was given back after each cut");
                    assertEquals(0, link.resends(), "so none was a new request");
                } else {
                    assertTrue(link.resends() > 0, "a cut caught a micro-commit on its way at least once");
                }

                until = System.nanoTime() + 10_000_000_000L;
                while (l.server().shard().openTransactions() > 0 && System.nanoTime() < until) {
                    Thread.sleep(5);
                }
                assertEquals(0, l.server().shard().openTransactions(), "nothing left open on the server");
            }
        }
    }
}
