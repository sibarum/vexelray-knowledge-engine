package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.PriorityInfo;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.time.ManualClock;
import dev.vexelray.knowledge.txn.PrioritySettings;
import dev.vexelray.knowledge.txn.SequencerConfig;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.txn.Step;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Priority transactions (slice 6 plan §8), on a clock the test moves: each way one ends, each limit, each thing it
 * holds, how claims overlap, and what everyone else sees. In process, on daemons and through a client, whose inserts
 * are refused at the transaction's next other call, so a test that expects a refusal makes one ({@link #now}).
 */
final class ClaimTest {

    static final long X = SequencerConfig.DEFAULT.deadlineMicros();
    static final long AGE = 20 * X;
    static final ShardSettings SETTINGS = EngineTest.SETTINGS.with(new PrioritySettings(20, 3, AGE));

    static final TableDef TEAM = TableDef.builder("team").column("name", ColumnType.TEXT).notNull().build();
    static final TableDef PERSON = TableDef.builder("person")
            .column("name", ColumnType.TEXT).notNull()
            .column("email", ColumnType.TEXT)
            .column("team", ColumnType.ID).references("team", DeleteRule.RESTRICT)
            .uniqueIndex("person_email", "email")
            .index("person_name", "name")
            .build();
    static final TableDef FOLDER = TableDef.builder("folder")
            .column("root", ColumnType.ID).notNull().references("team", DeleteRule.CASCADE).parent()
            .column("name", ColumnType.TEXT).build();
    static final TableDef DOC = TableDef.builder("doc")
            .column("folder", ColumnType.ID).notNull().references("folder", DeleteRule.CASCADE).parent()
            .column("title", ColumnType.TEXT).build();

    final FaultyFileIO io = new FaultyFileIO();
    final ManualClock clock = new ManualClock(1_000_000_000_000L);
    LocalDriver driver;
    Engine e;
    Id red;
    Id blue;
    Id ada;
    Id bob;

    @BeforeEach
    void open() throws IOException {
        start();
        for (TableDef t : List.of(TEAM, PERSON, FOLDER, DOC)) {
            assertTrue(e.ddl(Ddl.createTable(t)).committed());
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            red = t.insert("team", Row.of("red"));
            blue = t.insert("team", Row.of("blue"));
            ada = t.insert("person", Row.of("Ada", "ada@x", red));
            bob = t.insert("person", Row.of("Bob", "bob@x", null));
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
    }

    void start() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, SETTINGS.with(clock), driver);
    }

    /** Skips a test that holds back the suite's own steps, where a host's daemons run them. */
    static void stepped() {
        Assumptions.assumeTrue(Hosts.name().equals("the suite's driver"), "holds back a step, which " + Hosts.name()
                + " runs");
    }

    /** {@code work}, with every refusal in it thrown by now: over a link an insert's is met by the next other call. */
    static void now(Txn t, Consumer<Txn> work) {
        work.accept(t);
        t.snapshot();
    }

    /** No transaction is open: in process, by the shard's count. */
    void noneOpen(String what) {
        assertEquals(List.of(), e.security().priorities(), what);
        if (e instanceof ShardEngine in) {
            assertEquals(0, in.shard().openTransactions(), what);
        }
    }

    @AfterEach
    void close() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static TxnOptions priority(Claim... claims) {
        return TxnOptions.snapshot().withPriority(claims);
    }

    static Row person(String name, String email, Id team) {
        return Row.of(name, email, team);
    }

    Outcome alone(Consumer<Txn> work) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            work.accept(t);
            return t.commit(CommitOptions.none());
        }
    }

    /** Refused at the write call, naming a claim. */
    Outcome.Claimed claimed(Consumer<Txn> work) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            WriteRefused x = assertThrows(WriteRefused.class, () -> now(t, work));
            return assertInstanceOf(Outcome.Claimed.class, x.outcome());
        }
    }

    void untilTrue(BooleanSupplier done, String what) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!done.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, what);
            Thread.sleep(1);
        }
    }

    // ---- what it is for ----

    @Test
    void itCommitsLongPastTheDeadlineWhileOthersAreRefused() {
        try (Txn p = e.begin(priority(Claim.rows("person", ada)))) {
            for (int i = 0; i < 4; i++) {
                clock.advance(X);
                assertEquals(1, claimed(t -> t.update("person", ada, person("Eve", null, null))).rows().size());
                assertTrue(alone(t -> t.update("person", bob, person("Bob", "bob@x", null))).committed());
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    assertEquals("Ada", t.get("person", ada).orElseThrow().get(0), "reads are never refused");
                }
            }
            p.update("person", ada, person("Ada L", "ada@x", red));
            assertTrue(p.commit(CommitOptions.none()).committed());
        }
        assertTrue(alone(t -> t.update("person", ada, person("Ada", "ada@x", red))).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("person", bob, person("Bob", null, null));
            clock.advance(X + 1);
            assertInstanceOf(Outcome.DeadlineExceeded.class, t.commit(CommitOptions.none()), "others have a deadline");
        }
    }

    @Test
    void aWriteOutsideItsClaimsClaimsItsRowOrIsRefusedThere() {
        try (Txn p = e.begin(priority())) {
            p.update("person", bob, person("Rob", "bob@x", null));
            claimed(t -> t.delete("person", bob));
            assertTrue(alone(t -> t.update("person", ada, person("Eve", "ada@x", red))).committed(), "not claimed");
            WriteRefused x = assertThrows(WriteRefused.class,
                    () -> p.update("person", ada, person("Ada", "new@x", red)));
            assertInstanceOf(Outcome.Conflict.class, x.outcome(), "it changed after the snapshot");
            // The refused call left nothing: not the row, and not its index entries.
            assertEquals("Ada", p.get("person", ada).orElseThrow().get(0));
            assertTrue(alone(t -> t.insert("person", person("New", "new@x", null))).committed(), "nor a hold");
            clock.advance(3 * X);
            assertTrue(p.commit(CommitOptions.none()).committed(), "and it can go on without it");
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals("Rob", t.get("person", bob).orElseThrow().get(0));
            assertEquals("Eve", t.get("person", ada).orElseThrow().get(0));
        }
    }

    @Test
    void aCommitOfWritesMadeBeforeTheClaimEndsClaimed() {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("person", ada, person("Eve", null, null));
            try (Txn p = e.begin(priority(Claim.rows("person", ada)))) {
                assertInstanceOf(Outcome.Claimed.class, t.commit(CommitOptions.none()));
            }
        }
    }

    @Test
    void aMicroCommitEndsClaimedAndOneResentAsItFirstDid() {
        byte[] key = {1, 2, 3};
        try (CommitStream s = e.stream()) {
            List<Write> w = List.of(Write.put("person", ada, person("Ada", "ada@x", blue)));
            assertTrue(s.send(null, w, CommitOptions.idempotencyKey(key)).join().committed());
            try (Txn p = e.begin(priority(Claim.table("person")))) {
                assertInstanceOf(Outcome.Claimed.class, s.send(null, w, CommitOptions.none()).join());
                Outcome again = s.send(null, w, CommitOptions.idempotencyKey(key)).join();
                assertInstanceOf(Outcome.Duplicate.class, again);
                assertTrue(again.committed(), "whatever is claimed now");
            }
        }
    }

    // ---- each way it ends (§1 item 4) ----

    /** After it ends as {@code how} does, a normal write to what it claimed goes through, and nothing is held back. */
    void ends(String how, Consumer<Txn> ending) {
        Txn p = e.begin(priority(Claim.rows("person", ada)));
        p.update("person", bob, person("Rob", "bob@x", null));
        claimed(t -> t.update("person", ada, person("Ada", "ada@x", red)));
        ending.accept(p);
        for (Id id : List.of(ada, bob)) {
            String email = id.equals(ada) ? "ada@x" : "bob@x";
            assertTrue(alone(t -> t.update("person", id, person("After", email, null))).committed(), how);
        }
        noneOpen(how);
        p.close();
        noneOpen(how + ", and closing it after changes nothing");
    }

    void over(Txn p, String why) {
        EngineException x = assertThrows(EngineException.class, () -> p.get("person", ada));
        assertTrue(x.getMessage().contains(why), x.getMessage());
        assertThrows(EngineException.class, () -> p.commit(CommitOptions.none()));
    }

    @Test
    void itsClaimsGoHoweverItEnds() {
        ends("committed", p -> assertTrue(p.commit(CommitOptions.none()).committed()));
        ends("closed", Txn::close);
        ends("ended by an admin", p -> {
            List<PriorityInfo> open = e.security().priorities();
            assertEquals(1, open.size());
            assertTrue(e.security().endPriority(open.getFirst().id()));
            assertFalse(e.security().endPriority(open.getFirst().id()), "it has ended");
            over(p, "ended by " + Role.OWNER);
        });
        ends("aged, seen by its own call", p -> {
            driver.hold(Step.COMPACTOR, true);
            clock.advance(AGE);
            over(p, "knowledge.priority.age");
            driver.hold(Step.COMPACTOR, false);
        });
        ends("aged, idle", p -> {
            clock.advance(AGE);
            try {
                untilTrue(() -> e.security().priorities().isEmpty(), "the compactor's step ends it");
            } catch (InterruptedException x) {
                throw new AssertionError(x);
            }
            over(p, "knowledge.priority.age");
        });
        ends("over its rows", p -> {
            EngineException x = assertThrows(EngineException.class, () -> {
                for (int i = 0; i < 30; i++) {
                    p.insert("team", Row.of("t" + i));
                }
                p.snapshot();
            });
            assertTrue(x.getMessage().contains("knowledge.priority.rows"), x.getMessage());
            over(p, "knowledge.priority.rows");
        });
        ends("over its bytes", p -> {
            EngineException x = assertThrows(EngineException.class, () -> {
                for (int i = 0; i < 10; i++) {
                    p.insert("team", Row.of("x".repeat(200_000)));
                }
                p.snapshot();
            });
            assertTrue(x.getMessage().contains("more than a commit holds"), x.getMessage());
            over(p, "more than a commit holds");
        });
        ends("a constraint broken", p -> {
            p.update("person", bob, person("Rob", "ada@x", null));
            assertInstanceOf(Outcome.ConstraintViolated.class, p.commit(CommitOptions.none()));
        });
        ends("a restricted delete", p -> {
            alone(t -> t.insert("person", person("Cy", null, blue)));
            try (Txn q = e.begin(priority())) {
                q.delete("team", blue);
                assertInstanceOf(Outcome.ConstraintViolated.class, q.commit(CommitOptions.none()));
            }
            p.close();
        });
    }

    @Test
    void aCrashEndsItAndNothingOfItIsKept() throws IOException {
        Txn p = e.begin(priority(Claim.table("person")));
        p.update("person", ada, person("Eve", "ada@x", red));
        e.close();
        start();
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals("Ada", t.get("person", ada).orElseThrow().get(0));
        }
        assertTrue(alone(t -> t.update("person", ada, person("Ada", "ada@x", red))).committed());
    }

    // ---- limits ----

    @Test
    void whatItMayClaimAndHowManyMayBeOpen() {
        List<Id> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            many.add(Id.of(red.classifier(), 1, 1, i));
        }
        assertThrows(EngineException.class, () -> e.begin(priority(Claim.rows("team", many))));
        alone(t -> {
            for (int i = 0; i < 19; i++) {
                t.insert("team", Row.of("t" + i));
            }
        });
        EngineException x = assertThrows(EngineException.class, () -> e.begin(priority(Claim.table("team"))));
        assertTrue(x.getMessage().contains("20 rows"), "21 rows are in it: " + x.getMessage());
        assertTrue(alone(t -> t.update("team", red, Row.of("red"))).committed(), "and none is claimed");
        List<Txn> open = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            open.add(e.begin(priority()));
        }
        assertThrows(EngineException.class, () -> e.begin(priority()));
        open.getFirst().close();
        open.add(e.begin(priority()));
        open.forEach(Txn::close);
        assertThrows(IllegalArgumentException.class, () -> TxnOptions.readCommitted().withPriority());
        assertThrows(IllegalArgumentException.class, () -> TxnOptions.trustedAt(Timestamp.ZERO).withPriority());
        assertThrows(EngineException.class, () -> e.begin(priority(Claim.table("nothing"))));
        assertThrows(EngineException.class, () -> e.begin(priority(Claim.table("$table"))));
        assertThrows(EngineException.class, () -> e.begin(priority(Claim.rows("team", ada))), "not a team");
        noneOpen("none that was refused");
    }

    /** Before slice 6 a commit over one log record failed the sequencer, and with it the shard. */
    @Test
    void aCommitLargerThanALogRecordIsRefusedAndTheShardGoesOn() {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("team", Row.of("kept"));
            assertThrows(EngineException.class, () -> now(t, o -> o.insert("team", Row.of("x".repeat(1 << 20)))));
            assertTrue(t.commit(CommitOptions.none()).committed(), "without the refused write");
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = 0; i < 5; i++) {
                t.insert("team", Row.of("x".repeat(209_000)));
            }
            // As near the limit as rows come: what is counted is at least what the record takes.
            t.insert("team", Row.of("x".repeat((1 << 20) - 5 * 209_000 - 256 - 6 * 60)));
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        assertThrows(EngineException.class, () -> {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                t.insert("team", Row.of("x"));
                t.commit(CommitOptions.idempotencyKey(new byte[1 << 20]));
            }
        });
        assertTrue(alone(t -> t.insert("team", Row.of("after"))).committed());
    }

    // ---- what it holds (P-3) ----

    /**
     * What another transaction does to something {@code work} relies on: it is refused as claimed while a priority
     * transaction did the work, which commits. An ordinary transaction that did the same loses instead.
     */
    void holds(String what, Consumer<Txn> work, Consumer<Txn> other) {
        try (Txn p = e.begin(priority())) {
            now(p, work);
            assertFalse(claimed(other).rows().isEmpty(), what);
            clock.advance(2 * X);
            assertTrue(p.commit(CommitOptions.none()).committed(), what);
        }
    }

    @Test
    void itHoldsARowItReferences() {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("person", person("Cy", null, blue));
            assertTrue(alone(o -> o.update("team", blue, Row.of("navy"))).committed());
            assertInstanceOf(Outcome.Conflict.class, t.commit(CommitOptions.none()), "without a hold");
        }
        holds("a referenced row", p -> p.insert("person", person("Cy", null, blue)), o -> o.delete("team", blue));
    }

    @Test
    void itHoldsTheReferencesToARowItDeletes() {
        holds("a reference to a deleted row", p -> p.delete("team", blue),
                o -> o.insert("person", person("Cy", null, blue)));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertTrue(t.get("team", blue).isEmpty());
        }
    }

    @Test
    void itHoldsAUniqueValue() {
        holds("a unique value", p -> p.insert("person", person("Cy", "cy@x", null)),
                o -> o.insert("person", person("Di", "cy@x", null)));
        // Two priority transactions cannot both have it either.
        try (Txn p = e.begin(priority()); Txn q = e.begin(priority())) {
            now(p, o -> o.insert("person", person("Di", "di@x", null)));
            assertInstanceOf(Outcome.Claimed.class, assertThrows(WriteRefused.class,
                    () -> now(q, o -> o.insert("person", person("Ed", "di@x", null)))).outcome());
            q.insert("person", person("Ed", "ed@x", null));
            assertTrue(p.commit(CommitOptions.none()).committed());
            assertTrue(q.commit(CommitOptions.none()).committed());
        }
    }

    @Test
    void itHoldsItsTablesDefinitions() {
        for (Claim[] claims : new Claim[][] {{}, {Claim.rows("person", ada)}}) {
            try (Txn p = e.begin(priority(claims))) {
                if (claims.length == 0) {
                    p.update("person", ada, person("Ada", "ada@x", red));
                }
                assertInstanceOf(Outcome.Claimed.class, e.ddl(Ddl.addColumn("person", "age" + claims.length,
                        ColumnType.INT4)));
                assertInstanceOf(Outcome.Claimed.class, e.ddl(Ddl.dropTable("person")));
                assertTrue(e.ddl(Ddl.addColumn("doc", "size" + claims.length, ColumnType.INT4)).committed());
                p.update("person", bob, person("Bob", "bob@x", null));
                assertTrue(p.commit(CommitOptions.none()).committed());
            }
        }
        assertTrue(e.ddl(Ddl.addColumn("person", "age", ColumnType.INT4)).committed());
    }

    // ---- overlaps ----

    void refusedToBegin(Claim... claims) {
        WriteRefused x = assertThrows(WriteRefused.class, () -> e.begin(priority(claims)));
        assertInstanceOf(Outcome.Claimed.class, x.outcome());
    }

    @Test
    void claimsOfRowsAndTablesOverlapAsTheyShould() {
        try (Txn p = e.begin(priority(Claim.rows("person", ada)))) {
            refusedToBegin(Claim.rows("person", bob, ada));
            refusedToBegin(Claim.table("person"));
            assertTrue(alone(t -> t.update("person", bob, person("Bob", "bob@x", null))).committed(),
                    "a refused begin claims nothing");
            try (Txn q = e.begin(priority(Claim.rows("person", bob), Claim.table("team")))) {
                claimed(t -> t.insert("team", Row.of("green")));
                // Both hold the definition of person; q writes team, which p may not rely on now.
                WriteRefused x = assertThrows(WriteRefused.class,
                        () -> p.update("person", ada, person("Ada", "ada@x", blue)));
                assertInstanceOf(Outcome.Claimed.class, x.outcome());
                p.update("person", ada, person("Ada", "ada@x", null));
                q.update("person", bob, person("Bob", "bob@x", red));
                assertTrue(p.commit(CommitOptions.none()).committed());
                assertTrue(q.commit(CommitOptions.none()).committed());
            }
        }
        // Two holds of one row.
        try (Txn p = e.begin(priority()); Txn q = e.begin(priority())) {
            p.insert("person", person("Cy", null, blue));
            q.insert("person", person("Di", null, blue));
            p.snapshot();
            q.snapshot();
            claimed(t -> t.update("team", blue, Row.of("navy")));
            assertTrue(p.commit(CommitOptions.none()).committed());
            claimed(t -> t.update("team", blue, Row.of("navy")));
            assertTrue(q.commit(CommitOptions.none()).committed());
        }
    }

    @Test
    void aSubtreeIsClaimedWithEverythingBelowIt() {
        Id[] ids = new Id[5];
        assertTrue(alone(t -> {
            ids[0] = t.insert("folder", Row.of(red, "a"));
            ids[1] = t.insert("folder", Row.of(red, "b"));
            ids[2] = t.insert("doc", Row.of(ids[0], "a1"));
            ids[3] = t.insert("doc", Row.of(ids[1], "b1"));
            ids[4] = t.insert("folder", Row.of(blue, "c"));
        }).committed());
        try (Txn p = e.begin(priority(Claim.subtree("folder", ids[0])))) {
            assertEquals(2, e.security().priorities().getFirst().rows(), "the folder and its doc");
            claimed(t -> t.update("doc", ids[2], Row.of(ids[0], "x")));
            claimed(t -> t.insert("doc", Row.of(ids[0], "new")));
            claimed(t -> t.reparent(Ref.of(ids[0]), Ref.of(blue)));
            refusedToBegin(Claim.rows("doc", ids[2]));
            refusedToBegin(Claim.subtree("team", red));
            assertTrue(alone(t -> t.update("doc", ids[3], Row.of(ids[1], "x"))).committed(), "beside it");
            try (Txn q = e.begin(priority(Claim.subtree("folder", ids[1])))) {
                q.delete("folder", ids[1]);
                assertTrue(q.commit(CommitOptions.none()).committed());
            }
            clock.advance(2 * X);
            p.reparent(Ref.of(ids[0]), Ref.of(blue));
            assertTrue(p.commit(CommitOptions.none()).committed());
        }
        assertTrue(alone(t -> t.update("doc", ids[2], Row.of(ids[0], "moved"))).committed());
        try (Txn p = e.begin(priority(Claim.rows("doc", ids[2])))) {
            claimed(t -> t.update("doc", ids[2], Row.of(ids[0], "y")));
            claimed(t -> t.delete("folder", ids[0]));
        }
        assertThrows(EngineException.class, () -> e.begin(priority(Claim.subtree("folder", ids[1]))), "deleted");
    }

    // ---- old versions ----

    @Test
    void whatItCanReadAndWhatItWouldConflictWithOutliveTheRetention() throws Exception {
        long old = AGE / 2;
        e.close();
        driver = new LocalDriver();
        e = Hosts.open(io, SETTINGS.with(clock).withRetention(X), driver);
        try (Txn p = e.begin(priority())) {
            assertTrue(alone(t -> t.delete("person", bob)).committed());
            assertTrue(alone(t -> t.update("person", ada, person("Eve", "eve@x", red))).committed());
            // Enough writes, over long enough, to flush and compact many times.
            for (int i = 0; i < 40; i++) {
                clock.advance(old / 40);
                int n = i;
                assertTrue(alone(t -> t.update("team", red, Row.of(("" + n).repeat(1500)))).committed());
            }
            Thread.sleep(50);
            assertEquals("Ada", p.get("person", ada).orElseThrow().get(0));
            assertEquals("Bob", p.get("person", bob).orElseThrow().get(0));
            assertEquals("red", p.get("team", red).orElseThrow().get(0));
            for (Id id : List.of(bob, ada)) {
                WriteRefused x = assertThrows(WriteRefused.class, () -> p.update("person", id, person("X", null, null)));
                assertInstanceOf(Outcome.Conflict.class, x.outcome(), "its delete's marker is still there");
            }
        }
    }

    // ---- an index build ----

    @Test
    void anIndexBuildWaitsForAPriorityTransactionToEnd() throws Exception {
        stepped();
        driver.hold(Step.BUILDER, true);
        CompletableFuture<Outcome> built = CompletableFuture.supplyAsync(() -> e.ddl(Ddl.addIndex("team",
                new IndexDef("team_name", List.of("name"), false))));
        untilTrue(() -> e.table("team").orElseThrow().indexes().stream().anyMatch(i -> i.name().equals("team_name")),
                "the index is being built");
        try (Txn p = e.begin(priority())) {
            p.update("team", red, Row.of("scarlet"));
            driver.hold(Step.BUILDER, false);
            Step builder = Hosts.inProcess(e).shard().steps().stream().filter(s -> s.name().equals(Step.BUILDER)).findFirst()
                    .orElseThrow();
            Thread.sleep(200);
            for (int i = 0; i < 20; i++) {
                assertFalse(builder.step(), "it waits, and does not spin");
            }
            assertFalse(built.isDone());
            assertEquals("committed", p.commit(CommitOptions.none()) instanceof Outcome.Committed ? "committed" : "not");
        }
        Outcome b = built.get(10, TimeUnit.SECONDS);
        assertTrue(b.committed(), b.toString());
    }

    /** Started so late that the versions at the schema change may be gone, a build takes a new snapshot, but not while
     * a priority transaction with an older one is open. */
    @Test
    void aBuildStartedLateWaitsForPriorityTransactionsToEnd() throws Exception {
        stepped();
        driver.hold(Step.BUILDER, true);
        CompletableFuture<Outcome> abandoned = CompletableFuture.supplyAsync(() -> e.ddl(Ddl.addIndex("team",
                new IndexDef("team_name", List.of("name"), false))));
        untilTrue(() -> e.table("team").orElseThrow().indexes().stream().anyMatch(i -> i.name().equals("team_name")),
                "the index is being built");
        clock.advance(SETTINGS.retentionMicros());
        try (Txn p = e.begin(priority())) {
            driver.hold(Step.BUILDER, false);
            Thread.sleep(100);
            assertFalse(abandoned.isDone());
            p.update("team", red, Row.of("scarlet"));
            assertInstanceOf(Outcome.Committed.class, p.commit(CommitOptions.none()));
        }
        assertTrue(abandoned.get(10, TimeUnit.SECONDS).committed());
        try (Txn t = e.begin(TxnOptions.snapshot());
             var c = t.scanIndex("team_name", dev.vexelray.knowledge.api.KeyRange.equal("scarlet"))) {
            assertTrue(c.next());
        }
    }

    // ---- who may, and what is recorded ----

    @Test
    void itNeedsThePrivilegeAndAGrantToWriteWhatItClaims() {
        for (SecurityChange c : List.of(new SecurityChange.CreateRole(Role.user("plain")),
                new SecurityChange.CreateRole(Role.user("prior").with(Privilege.COMMIT_PRIORITY)),
                new SecurityChange.CreateRole(Role.user("boss").with(Privilege.ADMIN)),
                new SecurityChange.AddGrant(Grant.on("prior", Action.SELECT, "person")),
                new SecurityChange.AddGrant(Grant.on("prior", Action.UPDATE, "person")),
                new SecurityChange.AddGrant(Grant.on("prior", Action.SELECT, "team")))) {
            assertTrue(e.security().change(c).committed());
        }
        assertThrows(AccessDenied.class, () -> Hosts.as(e, "plain").begin(priority()));
        Engine prior = Hosts.as(e, "prior");
        assertThrows(AccessDenied.class, () -> prior.begin(priority(Claim.table("team"))), "it may only read it");
        assertThrows(EngineException.class, () -> prior.begin(priority(Claim.table("doc"))), "it may not see it");
        Timestamp start = Timestamp.ofMicros(clock.nowMicros());
        clock.advance(1);
        try (Txn p = prior.begin(priority(Claim.table("person")))) {
            assertThrows(AccessDenied.class, () -> prior.security().priorities());
            assertThrows(AccessDenied.class, () -> prior.replicas().list());
            assertThrows(AccessDenied.class, () -> prior.security().endPriority(1));
            p.update("person", ada, person("Ada", "ada@x", null));
            Engine boss = Hosts.as(e, "boss");
            var replicas = boss.replicas().list();          // as many as the host runs (slice 7)
            assertEquals(1, replicas.stream().filter(dev.vexelray.knowledge.api.ReplicaInfo::leads).count());
            assertTrue(replicas.getFirst().records() > 0, replicas.toString());
            PriorityInfo i = boss.security().priorities().getFirst();
            assertEquals("prior", i.role());
            assertEquals(2, i.rows(), "the rows in the table");
            assertEquals(p.snapshot(), i.snapshot());
            assertTrue(i.bytes() > 0 && !i.begun().isAfter(i.snapshot()));
            assertTrue(boss.security().endPriority(i.id()));
        }
        prior.begin(priority()).close();
        List<String> audit = e.security().audit(start, Timestamp.MAX).stream()
                .filter(a -> a.event().startsWith("priority")).map(a -> a.role() + " " + a.event() + " "
                        + a.detail().replaceFirst("^\\d+: ", "")).toList();
        assertEquals(List.of("prior " + SecurityEvent.PRIORITY_BEGUN + " claimed table person",
                "prior " + SecurityEvent.PRIORITY_ENDED + " ended by boss",
                "prior " + SecurityEvent.PRIORITY_BEGUN + " claimed nothing yet",
                "prior " + SecurityEvent.PRIORITY_ENDED + " abandoned"), audit);
    }

    // ---- races ----

    /** Transactions that claim, write, commit, close and are ended by an admin at any moment leave no claim behind. */
    @Test
    void nothingIsLeftClaimedHoweverEndsRace() throws Exception {
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        AtomicInteger committed = new AtomicInteger();
        AtomicInteger ended = new AtomicInteger();
        AtomicInteger running = new AtomicInteger(3);
        List<Thread> threads = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            int seed = w;
            threads.add(Thread.ofPlatform().start(() -> {
                Random r = new Random(seed);
                try {
                    for (int i = 0; i < 400; i++) {
                        Id id = r.nextBoolean() ? red : blue;
                        try (Txn p = e.begin(r.nextBoolean() ? priority() : priority(Claim.rows("team", id)))) {
                            p.update("team", id, Row.of("w" + seed));
                            p.insert("person", person("P", null, id));
                            if (r.nextInt(4) != 0 && p.commit(CommitOptions.none()).committed()) {
                                committed.incrementAndGet();
                            }
                        } catch (EngineException x) {
                            // refused, over its rows, or ended
                        }
                    }
                } catch (Throwable x) {
                    errors.add(x);
                } finally {
                    running.decrementAndGet();
                }
            }));
        }
        while (running.get() > 0) {
            for (PriorityInfo p : e.security().priorities()) {
                if (p.id() % 3 == 0 && e.security().endPriority(p.id())) {
                    ended.incrementAndGet();
                }
            }
        }
        for (Thread t : threads) {
            t.join();
        }
        assertTrue(errors.isEmpty(), errors.toString());
        assertTrue(committed.get() > 20 && ended.get() > 20, committed + " committed, " + ended + " ended");
        noneOpen("after the races");
        for (Id id : List.of(red, blue)) {
            assertTrue(alone(t -> t.update("team", id, Row.of("after"))).committed());
        }
        assertTrue(e.ddl(Ddl.addColumn("team", "x", ColumnType.INT4)).committed(), "no hold either");
    }
}
