package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.EmbedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Waiting for an embedding version's coverage as a transaction begins, and what a search's audit record says of it
 * (slice 6 plan P-13).
 */
final class CoveringTest {

    static final String N1 = EmbedWorkTest.N1;
    static final long WAIT = 3_000;

    final FaultyFileIO io = new FaultyFileIO();
    final ExecutorService pool = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory());
    LocalDriver driver;
    Engine e;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS.withWait(WAIT).with(new EmbedSettings(1_000, 60_000_000, 64)), driver);
        assertTrue(e.ddl(Ddl.createTable(EmbedWorkTest.NOTE)).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(EmbedWorkTest.space(N1, false, EmbeddingState.BUILDING))).committed());
    }

    @AfterEach
    void close() {
        pool.shutdownNow();
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    /** The {@code k} notes nearest to a vector that every test's vector has a score against. */
    static Rel nearest(String space, int k) {
        return IrText.parseRel("(nearest (scan note c) c " + space + " dot (vec float32 2 \""
                + Base64.getEncoder().encodeToString(Vec.float32(1, 1).encoded()) + "\") " + k + " -)");
    }

    static final Pattern COVERED = Pattern.compile(", covered to (\\d+)\\.(\\d+), \\d+ of \\d+ stale$");

    /** What the search's audit line says is covered; {@link Timestamp#ZERO} if it says that nothing is yet. */
    static Timestamp covered(QueryResult r) {
        String line = r.audit().vectors().getFirst();
        Matcher m = COVERED.matcher(line);
        if (!m.find()) {
            assertTrue(line.contains(", not covered yet, "), line);
            return Timestamp.ZERO;
        }
        return new Timestamp(Long.parseLong(m.group(1)), Integer.parseInt(m.group(2)));
    }

    Id note(String text) {
        Id[] id = new Id[1];
        assertTrue(EntityTest.commit(e, t -> id[0] = t.insert("note", Row.of(text, null))).committed());
        return id[0];
    }

    Timestamp embed(EmbedWork w) {
        Outcome o = EmbedWorkTest.send(e, null, Write.embed(w, N1, Vec.float32(1, 2), null), CommitOptions.none());
        return ((Outcome.Committed) o).commitTs();
    }

    CompletableFuture<Txn> beginning(TxnOptions o) {
        return CompletableFuture.supplyAsync(() -> e.begin(o), pool);
    }

    static Txn get(CompletableFuture<Txn> f) throws Exception {
        return f.get(20, TimeUnit.SECONDS);
    }

    @Test
    void itBeginsOnceWhatWasCommittedBeforeHasItsVector() throws Exception {
        Id a = note("one");
        List<EmbedWork> first = EmbedWorkTest.work(e, N1, 1);
        CompletableFuture<Txn> f = beginning(TxnOptions.snapshot().covering(N1));
        Thread.sleep(200);
        assertFalse(f.isDone(), "one has no vector yet");
        Id b = note("two");                                     // after the call: not waited for
        Timestamp at = embed(first.getFirst());
        try (Txn t = get(f)) {
            assertFalse(t.snapshot().isBefore(at), "the snapshot is taken after the wait");
            QueryResult r = t.query(nearest(N1, 9));
            assertEquals(List.of(a), r.ids());
            assertTrue(covered(r).isAfter(Timestamp.ZERO), r.audit().vectors()::toString);
        }
        // An edit after the call is not waited for either; the next call waits for it.
        embed(EmbedWorkTest.work(e, N1, 1).getFirst());
        get(beginning(TxnOptions.snapshot().covering(N1))).close();
        assertTrue(EntityTest.commit(e, t -> t.update("note", b, Row.of("three", null))).committed());
        f = beginning(TxnOptions.snapshot().covering(N1));
        Thread.sleep(200);
        assertFalse(f.isDone());
        embed(EmbedWorkTest.work(e, N1, 1).getFirst());
        get(f).close();
    }

    @Test
    void itFailsAfterTheEnginesLimitAndSaysHowFarItIsCovered() {
        note("one");
        long before = System.nanoTime();
        String why = assertThrows(EngineException.class, () -> e.begin(TxnOptions.snapshot().covering(N1))).getMessage();
        long millis = (System.nanoTime() - before) / 1_000_000;
        assertTrue(millis >= WAIT * 9 / 10 && millis < 4 * WAIT, millis + " ms");
        assertTrue(why.matches("(?s).*embedding n@v1 is covered to \\d+\\.\\d+, not to \\d+\\.\\d+: 1 entities have no current"
                + " vector.*"), why);
        // Without it, nothing is waited for.
        e.begin(TxnOptions.snapshot()).close();
    }

    @Test
    void manyWaitAndNobodyElseIsHeldUp() throws Exception {
        note("one");
        List<CompletableFuture<Txn>> waiting = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            waiting.add(beginning(TxnOptions.snapshot().covering(N1)));
        }
        Thread.sleep(100);
        long before = System.nanoTime();
        note("two");
        for (EmbedWork w : EmbedWorkTest.work(e, N1, 9)) {
            embed(w);
        }
        for (EmbedWork w : e.take(N1, 9)) {
            embed(w);
        }
        for (CompletableFuture<Txn> f : waiting) {
            get(f).close();
        }
        assertTrue(System.nanoTime() - before < WAIT * 1_000_000 / 2, "held up by those that waited");
    }

    /** A search in the transaction that waited says so much is covered, however soon more is written and covered. */
    @Test
    void aSearchSaysTheCoverageItsTransactionWaitedFor() {
        for (int i = 0; i < 100; i++) {
            note("n" + i);
            Timestamp at = embed(EmbedWorkTest.work(e, N1, 1).getFirst());
            try (Txn t = e.begin(TxnOptions.snapshot().covering(N1))) {
                note("after " + i);
                Timestamp after = embed(EmbedWorkTest.work(e, N1, 1).getFirst());
                Timestamp said = covered(t.query(nearest(N1, 1)));
                assertFalse(said.isBefore(at), i + ": waited for " + at + ", and is told " + said);
                assertTrue(said.isBefore(after), i + ": told " + said + " of a snapshot before " + after);
            }
        }
    }

    /** With nothing to wait for but the applied watermark, held back by commits that no version is fed: told all the same. */
    @Test
    void commitsThatNoVersionIsOverEndAWaitToo() throws Exception {
        assertTrue(e.ddl(Ddl.createTable(dev.vexelray.knowledge.api.TableDef.builder("other")
                .column("n", dev.vexelray.knowledge.api.ColumnType.INT4).build())).committed());
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        List<java.util.concurrent.Future<?>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            writers.add(pool.submit(() -> {
                for (int i = 0; !stop.get(); i++) {
                    int n = i;
                    assertTrue(EntityTest.commit(e, t -> t.insert("other", Row.of(n))).committed());
                }
            }));
        }
        try {
            for (int i = 0; i < 200; i++) {
                e.begin(TxnOptions.snapshot().covering(N1)).close();
            }
        } finally {
            stop.set(true);
        }
        for (java.util.concurrent.Future<?> f : writers) {
            f.get(20, TimeUnit.SECONDS);
        }
    }

    @Test
    void whatItNamesMustBeThereAndKnowable() throws Exception {
        for (String none : List.of("n@v9", "n", "nothing")) {
            String why = assertThrows(EngineException.class, () -> e.begin(TxnOptions.snapshot().covering(none)))
                    .getMessage();
            assertTrue(why.contains(none.contains("@") ? "no embedding n@v9" : "no default version"), why);
        }
        assertThrows(IllegalArgumentException.class, () -> TxnOptions.trustedAt(new Timestamp(1, 0)).covering(N1));
        // By its base, once it is the default.
        assertTrue(e.ddl(Ddl.setEmbeddingState(N1, EmbeddingState.DEFAULT)).committed());
        get(beginning(TxnOptions.snapshot().covering("n"))).close();
        // A synchronous version is covered by every commit; one still building cannot be told.
        assertTrue(e.ddl(Ddl.createEmbedding(EmbedWorkTest.space("s@v1", true, EmbeddingState.BUILDING))).committed());
        EmbedWorkTest.assertRefused("still building", () -> e.begin(TxnOptions.snapshot().covering("s@v1")));
        assertTrue(e.ddl(Ddl.setEmbeddingState("s@v1", EmbeddingState.ACTIVE)).committed());
        get(beginning(TxnOptions.snapshot().covering("s@v1"))).close();
        // One retired while it is waited for.
        assertTrue(e.ddl(Ddl.setEmbeddingState("s@v1", EmbeddingState.DEFAULT)).committed());
        assertTrue(EntityTest.commit(e, t -> {
            Id id = t.insert("note", Row.of("one", null));
            t.embed("note", id, "s@v1", Vec.float32(1, 1), null);
        }).committed());
        CompletableFuture<Txn> f = beginning(TxnOptions.snapshot().covering(N1));
        Thread.sleep(100);
        assertTrue(e.ddl(Ddl.setEmbeddingState(N1, EmbeddingState.RETIRED)).committed());
        EmbedWorkTest.assertRefused("was retired or dropped", () -> {
            try {
                f.join();
            } catch (java.util.concurrent.CompletionException x) {
                throw x.getCause();
            }
        });
        EmbedWorkTest.assertRefused("is retired", () -> e.begin(TxnOptions.snapshot().covering(N1)));
    }

    /** With the other options: at each statement's snapshot, and before a priority transaction claims. */
    @Test
    void itGoesWithTheOtherOptions() throws Exception {
        Id a = note("one");
        CompletableFuture<Txn> committed = beginning(TxnOptions.readCommitted().covering(N1));
        CompletableFuture<Txn> priority = beginning(TxnOptions.snapshot().withPriority(Claim.table("note"))
                .covering(N1));
        Thread.sleep(200);
        assertFalse(committed.isDone() || priority.isDone());
        // It claims only after: this write is not refused.
        assertTrue(EntityTest.commit(e, t -> t.update("note", a, Row.of("one", "ann"))).committed());
        embed(EmbedWorkTest.work(e, N1, 1).getFirst());
        get(committed).close();
        try (Txn p = get(priority)) {
            assertThrows(EngineException.class, () -> EntityTest.commit(e, t -> t.delete("note", a)), "it is claimed");
            p.update("note", a, Row.of("two", null));
            assertTrue(p.commit(CommitOptions.none()).committed());
        }
    }

    @Test
    void aRoleWaitsOnlyForAVersionItSees() throws Exception {
        assertTrue(e.security().change(new SecurityChange.CreateRole(Role.user("bot"))).committed());
        Engine bot = Hosts.as(e, "bot");
        EmbedWorkTest.assertRefused("no embedding n@v1", () -> bot.begin(TxnOptions.snapshot().covering(N1)));
        assertTrue(e.security().change(new SecurityChange.AddGrant(Grant.on("bot", Action.SELECT, "note"))).committed());
        bot.begin(TxnOptions.snapshot().covering(N1)).close();
    }

    /** What the audit record says is of the statement's snapshot, not of now. */
    @Test
    void theAuditSaysHowFarASearchIsCoveredAndHowManyOfItsResultsAreStale() throws Exception {
        Id a = note("one");
        note("two");
        for (EmbedWork w : EmbedWorkTest.work(e, N1, 1)) {
            embed(w);
        }
        get(CompletableFuture.supplyAsync(() -> {
            for (EmbedWork w = null; w == null; ) {
                w = EmbedWorkTest.work(e, N1, 1).getFirst();
                embed(w);
            }
            return e.begin(TxnOptions.snapshot().covering(N1));
        }, pool)).close();
        try (Txn before = e.begin(TxnOptions.snapshot())) {
            Timestamp[] edited = new Timestamp[1];
            Outcome o = EntityTest.commit(e, t -> t.update("note", a, Row.of("changed", null)));
            edited[0] = ((Outcome.Committed) o).commitTs();
            try (Txn after = e.begin(TxnOptions.snapshot())) {
                QueryResult r = after.query(nearest(N1, 9));
                assertTrue(r.audit().vectors().getFirst().endsWith(", 1 of 2 stale"), r.audit().vectors()::toString);
                assertTrue(covered(r).isBefore(edited[0]), "covered past an edit that has no vector");
                embed(EmbedWorkTest.work(e, N1, 1).getFirst());
                e.begin(TxnOptions.snapshot().covering(N1)).close();        // covered past the edit by now
                r = after.query(nearest(N1, 9));
                assertTrue(covered(r).isBefore(edited[0]), "its vector is not in this snapshot");
                assertTrue(r.audit().vectors().getFirst().endsWith(", 1 of 2 stale"), r.audit().vectors()::toString);
            }
            assertTrue(before.query(nearest(N1, 9)).audit().vectors().getFirst().endsWith(", 0 of 2 stale"));
            assertTrue(before.query(nearest(N1, 1)).audit().vectors().getFirst().endsWith(", 0 of 1 stale"));
        }
        try (Txn now = e.begin(TxnOptions.snapshot())) {
            QueryResult r = now.query(nearest(N1, 9));
            assertTrue(r.audit().vectors().getFirst().endsWith(", 0 of 2 stale"), r.audit().vectors()::toString);
        }
    }
}
