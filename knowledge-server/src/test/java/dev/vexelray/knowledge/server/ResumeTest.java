package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.SessionLost;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.security.PriorityInfo;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sessions that outlive a link (slice 7 plan §1 item 12, N-10): a link cut anywhere costs a pause. What was open goes on,
 * nothing is done twice, and a client that stays away leaves nothing behind. {@link SessionTest} has the messages one by
 * one, and {@link LostStreamTest} the micro-commits.
 */
final class ResumeTest {

    static final TableDef ITEM = TableDef.builder("item").column("n", ColumnType.INT4).notNull().build();
    static final int CUTS = Integer.getInteger("knowledge.resume.cuts", 40);
    static final int ROWS = 35;
    static final int ADDED = 5;

    @TempDir
    Path dir;

    private ClientHost.Linked open(Relay relay, int port, String resume) throws Exception {
        return ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), "tcp:127.0.0.1:" + port,
                relay.address(), "--knowledge.session.resume=" + resume);
    }

    /** A transaction of every kind of request, each of which would show if it were done twice, or not at all. */
    private static final class Script {
        final ClientEngine e;
        final Id counter;
        int count;
        List<Id> added = new ArrayList<>();

        Script(ClientEngine e) {
            this.e = e;
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            Id[] first = new Id[1];
            assertTrue(PriorityLinkTest.alone(e, t -> {
                first[0] = t.insert("item", Row.of(0));
                for (int i = 1; i < ROWS; i++) {
                    t.insert("item", Row.of(-i));
                }
            }).committed());
            counter = first[0];
        }

        void run(TxnOptions options) {
            List<Id> now = new ArrayList<>();
            try (Txn t = e.begin(options)) {
                int n = (Integer) t.get("item", counter).orElseThrow().get(0);
                assertEquals(count, n, "each run counted once");
                t.update("item", counter, Row.of(n + 1));
                added.forEach(id -> t.delete("item", id));
                for (int i = 0; i < ADDED; i++) {
                    now.add(t.insert("item", Row.of(1_000 + i)));
                }
                int seen = 0;
                try (RowCursor c = t.scan("item")) {        // several pages
                    while (c.next()) {
                        seen++;
                    }
                }
                assertEquals(ROWS + ADDED, seen, "each row once");
                assertEquals(ROWS + ADDED, t.query(new Rel.Scan("item", "i")).rows().size());
                Outcome o = t.commit(CommitOptions.none());
                assertTrue(o instanceof Outcome.Committed, "the first answer, not a second's: " + o);
            }
            count++;
            added = now;
        }
    }

    private void cutEverywhere(TxnOptions options) throws Exception {
        long seed = Long.getLong("knowledge.cuts.seed", System.nanoTime());
        System.out.println("[resume] seed " + seed);
        Random random = new Random(seed);
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "30s");
            try (ClientEngine whole = l.engine()) {
                Script s = new Script(new ClientEngine(whole.link(), () -> { }, 60_000, 10));
                s.run(options);
                int cuts = 0;
                for (boolean up : new boolean[]{true, false}) {
                    long before = relay.carried(up);
                    s.run(options);
                    long all = relay.carried(up) - before;
                    for (int i = 0; i < CUTS; i++) {
                        relay.cutAfter(up, all * i / CUTS + random.nextLong(all / CUTS));
                        s.run(options);
                        if (!relay.cutNoMore()) {
                            cuts++;
                        }
                        int now = cuts;
                        PriorityLinkTest.until(() -> relay.carrying() && whole.link().resumed() == now,
                                "back after cut " + now + ": " + whole.link().resumed());
                    }
                }
                System.out.println("[resume] " + cuts + " cuts in " + s.count + " transactions");
                assertTrue(cuts > CUTS, "most of them fell within a transaction");
                assertEquals(0, whole.link().session(), "it is one session throughout");
                assertEquals(0, whole.link().settles());
                assertEquals(0, l.server().shard().openTransactions());
                assertEquals(1, logins(whole, "SCRAM-SHA-256"), "one session was begun");
            }
        }
    }

    private static long logins(ClientEngine e, String detail) {
        return e.security().audit(dev.vexelray.knowledge.api.Timestamp.ZERO, null).stream()
                .filter(a -> a.event().equals("login") && a.detail().equals(detail)).count();
    }

    @Test
    void aTransactionCarriesOnWhereverItsLinkIsCut() throws Exception {
        cutEverywhere(TxnOptions.snapshot());
    }

    @Test
    void soDoesAPriorityOne() throws Exception {
        cutEverywhere(TxnOptions.snapshot().withPriority(Claim.table("item")));
    }

    /** Schema changes, which belong to no transaction and would be refused if done twice. */
    @Test
    void aSchemaChangeIsMadeOnce() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "30s");
            try (ClientEngine e = l.engine()) {
                for (int i = 0; i < 20; i++) {
                    relay.cutAfter(i % 2 == 0, 10L * i);
                    assertTrue(e.ddl(Ddl.createTable(TableDef.builder("t" + i).column("n", ColumnType.INT4).build()))
                            .committed());
                    relay.cutNoMore();
                }
                assertTrue(e.link().resumed() > 5, "cut " + e.link().resumed() + " times");
            }
        }
    }

    /** While its client is away a priority transaction keeps its claims, and an administrator sees that it is away. */
    @Test
    void aPriorityTransactionKeepsItsClaimsWhileItsClientIsAway() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "30s");
            Shard shard = l.server().shard();
            try (ClientEngine e = l.engine();
                 ClientEngine admin = KnowledgeClient.connect("tcp:127.0.0.1:" + port, ClientHost.credentials("tcp:"))) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                Id[] row = new Id[1];
                assertTrue(PriorityLinkTest.alone(e, t -> row[0] = t.insert("item", Row.of(0))).committed());
                try (Txn p = e.begin(TxnOptions.snapshot().withPriority(Claim.table("item")))) {
                    p.update("item", row[0], Row.of(1));
                    assertFalse(admin.security().priorities().getFirst().away());
                    relay.refusing = true;
                    relay.cut();
                    PriorityLinkTest.until(() -> admin.security().priorities().stream().anyMatch(PriorityInfo::away),
                            "it is seen to be away");
                    assertThrows(WriteRefused.class, () -> PriorityLinkTest.shardWrite(shard, row[0]), "it claims still");
                    CompletableFuture<Id> insert = CompletableFuture.supplyAsync(() -> {
                        Id id = p.insert("item", Row.of(2));
                        p.snapshot();
                        return id;
                    });
                    Thread.sleep(300);
                    assertFalse(insert.isDone(), "it waits for the link");
                    relay.refusing = false;
                    insert.get(30, TimeUnit.SECONDS);
                    assertFalse(admin.security().priorities().getFirst().away());
                    assertTrue(p.commit(CommitOptions.none()).committed());
                }
                assertEquals(2, PriorityLinkTest.count(e));
            }
        }
    }

    @Test
    void aClientAwayForTooLongLeavesNothingBehind() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "1s");
            Shard shard = l.server().shard();
            try (ClientEngine e = l.engine()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                assertTrue(PriorityLinkTest.alone(e, t -> {
                    for (int i = 0; i < 30; i++) {
                        t.insert("item", Row.of(i));
                    }
                }).committed());
                ClientEngine paged = new ClientEngine(e.link(), () -> { }, 60_000, 10);
                Txn p = e.begin(TxnOptions.snapshot().withPriority(Claim.table("item")));
                Txn t = paged.begin(TxnOptions.snapshot());
                RowCursor c = t.scan("item");
                assertTrue(c.next());
                relay.refusing = true;
                long cut = System.nanoTime();
                relay.cut();
                PriorityLinkTest.until(() -> shard.priorities().isEmpty() && shard.openTransactions() == 0,
                        "nothing is held for it");
                long after = (System.nanoTime() - cut) / 1_000_000;
                assertTrue(after >= 900 && after < 5_000, "after " + after + " ms");
                CompletableFuture<Outcome> commit = p.commitAsync(CommitOptions.none());
                relay.refusing = false;
                Exception x = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> commit.get(30, TimeUnit.SECONDS));
                assertTrue(x.getCause() instanceof SessionLost, x.toString());
                assertThrows(SessionLost.class, () -> {
                    while (c.next()) {
                        // to the end of its page
                    }
                });
                assertThrows(SessionLost.class, t::snapshot);
                c.close();
                t.close();
                assertEquals(30, PriorityLinkTest.count(e), "and it goes on in a new session");
                assertEquals(1, e.link().session());
            }
        }
    }

    /** Closing says so, and takes everything open with it at once; only a client that vanishes is waited for. */
    @Test
    void aClientThatClosesIsNotWaitedFor() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "30s");
            Shard shard = l.server().shard();
            try (ClientEngine e = l.engine()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                ClientEngine other = KnowledgeClient.connect(relay.address(), ClientHost.credentials("tcp:"));
                other.begin(TxnOptions.snapshot().withPriority(Claim.table("item")));
                assertEquals(1, shard.priorities().size());
                other.close();
                assertEquals(0, shard.priorities().size());
                assertEquals(0, shard.openTransactions());
            }
        }
    }

    /**
     * A machine that vanishes closes nothing, so neither end is told. The runtime notices after 30 s of silence, and the
     * session goes on by a new link. It takes that long, so it stands for both ends at once. An ordinary transaction that
     * writes must commit within 30 s of its snapshot (δ), so by then one is too late; a priority one is not.
     */
    @Test
    void aLinkThatDiesSilentlyIsNoticed() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = open(relay, port, "30s");
            try (ClientEngine e = l.engine()) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                try (Txn t = e.begin(TxnOptions.snapshot().withPriority(Claim.table("item")))) {
                    t.insert("item", Row.of(1));
                    t.snapshot();
                    relay.stall();
                    long from = System.nanoTime();
                    t.insert("item", Row.of(2));
                    t.snapshot();
                    long took = (System.nanoTime() - from) / 1_000_000;
                    System.out.println("[resume] a silent link was given up after " + took + " ms");
                    assertTrue(took < 33_000, "it took " + took + " ms");
                    Outcome o = t.commit(CommitOptions.none());
                    assertTrue(o instanceof Outcome.Committed, o.toString());
                }
                assertEquals(1, e.link().resumed());
                assertEquals(2, PriorityLinkTest.count(e));
            }
        }
    }
}
