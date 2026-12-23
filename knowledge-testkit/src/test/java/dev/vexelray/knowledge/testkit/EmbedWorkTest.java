package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.EmbedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Embedding work and the vectors that come back (slice 6 plan §6.4, §6.5): what is handed out, to whom and for how
 * long; each way a vector is refused; and when an asynchronous version may become active (P-14).
 */
final class EmbedWorkTest {

    static final TableDef NOTE = TableDef.builder("note")
            .column("text", ColumnType.TEXT).notNull()
            .column("owner", ColumnType.TEXT)
            .build();

    static EmbeddingDef space(String key, boolean synchronous, EmbeddingState state) {
        return new EmbeddingDef(key, List.of("note"), List.of("text"), ElementType.FLOAT32, 2, synchronous, List.of(),
                null, state);
    }

    static final String N1 = "n@v1";
    static final Vec V = Vec.float32(1, 2);
    static final long LEASE = 1_500_000;

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine e;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS.with(new EmbedSettings(1_000, LEASE, 4)), driver);
        assertTrue(e.ddl(Ddl.createTable(NOTE)).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(space(N1, false, EmbeddingState.BUILDING))).committed());
    }

    @AfterEach
    void close() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    Outcome txn(Consumer<Txn> body) {
        return EntityTest.commit(e, body);
    }

    Id note(String text) {
        Id[] id = new Id[1];
        assertTrue(txn(t -> id[0] = t.insert("note", Row.of(text, null))).committed());
        return id[0];
    }

    void edit(Id id, String text) {
        assertTrue(txn(t -> t.update("note", id, Row.of(text, null))).committed());
    }

    /** Work from {@code from}, waiting for the tracker to come to it. */
    static List<EmbedWork> work(Engine from, String space, int n) {
        for (long end = System.nanoTime() + 20_000_000_000L; ; ) {
            List<EmbedWork> w = from.take(space, n);
            if (!w.isEmpty()) {
                return w;
            }
            assertTrue(System.nanoTime() < end, "no work came: " + from.coverage(space));
            Thread.onSpinWait();
        }
    }

    EmbedWork one() {
        List<EmbedWork> w = work(e, N1, 1);
        assertEquals(1, w.size());
        return w.getFirst();
    }

    static Outcome send(Engine to, Timestamp at, Write w, CommitOptions o) {
        try (CommitStream s = to.stream()) {
            return s.send(at, List.of(w), o).join();
        }
    }

    Outcome send(EmbedWork w) {
        return send(e, null, Write.embed(w, N1, V, null), CommitOptions.none());
    }

    CoverageInfo covered(Timestamp to) {
        for (long end = System.nanoTime() + 20_000_000_000L; ; ) {
            CoverageInfo i = e.coverage(N1);
            if (!i.covered().isBefore(to)) {
                return i;
            }
            assertTrue(System.nanoTime() < end, "not covered to " + to + ": " + i);
            Thread.onSpinWait();
        }
    }

    Embedded vector(Id id) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.vector("note", id, N1).orElse(null);
        }
    }

    // ---- handing out ----

    @Test
    void workIsHandedOutOnceAndItsVectorCoversTheVersion() {
        Id a = note("one");
        EmbedWork w = one();
        assertEquals(new EmbedWork("note", a, Row.of("one"), w.token()), w);
        assertEquals(List.of(), e.take(N1, 9), "it is out already");
        Outcome.Committed o = assertInstanceOf(Outcome.Committed.class, send(w));
        assertEquals(V, vector(a).vec());
        assertTrue(!vector(a).stale());
        assertEquals(0, covered(o.commitTs()).pending());
        assertEquals(List.of(), e.take(N1, 9));
    }

    @Test
    void theLongestWithoutComesFirstAndAtMostTheLimitAreOut() {
        List<Id> ids = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ids.add(note("n" + i));
        }
        awaitPending(10);
        List<EmbedWork> w = e.take(N1, 100);
        assertEquals(ids.subList(0, 4), w.stream().map(EmbedWork::id).toList(), "knowledge.embed.inflight is 4");
        assertEquals(List.of(), e.take(N1, 100));
        Outcome.Committed o = assertInstanceOf(Outcome.Committed.class, send(w.getFirst()));
        awaitPending(9);
        assertTrue(o.committed());
        assertEquals(List.of(ids.get(4)), e.take(N1, 100).stream().map(EmbedWork::id).toList());
    }

    void awaitPending(int n) {
        for (long end = System.nanoTime() + 20_000_000_000L; e.coverage(N1).pending() != n; ) {
            assertTrue(System.nanoTime() < end, n + " never pending: " + e.coverage(N1));
            Thread.onSpinWait();
        }
    }

    @Test
    void workNobodyFinishesIsHandedOutAgainAfterItsLease() {
        note("one");
        long before = System.nanoTime();
        EmbedWork w = one();
        assertEquals(w, one(), "the same again");
        assertTrue(System.nanoTime() - before >= LEASE * 1_000, "before its lease ended");
    }

    // ---- refusing ----

    @Test
    void aVectorOfOldSourcesIsStaleAndItsEntityComesRoundAtOnce() {
        Id a = note("one");
        EmbedWork w = one();
        edit(a, "two");
        long before = System.nanoTime();
        assertEquals(new Outcome.Stale(List.of("note " + a)), send(w));
        assertEquals(null, vector(a), "nothing is written");
        EmbedWork again = one();
        assertEquals(Row.of("two"), again.sources());
        assertTrue(System.nanoTime() - before < LEASE * 500, "it waited for the lease to end");
        assertTrue(send(again).committed());
        // Another column's change does not waste the work; a change back accepts it.
        edit(a, "three");
        EmbedWork third = one();
        edit(a, "four");
        assertTrue(txn(t -> t.update("note", a, Row.of("three", "alice"))).committed());
        assertTrue(send(third).committed());
        assertTrue(!vector(a).stale());
    }

    @Test
    void aVectorForADeletedEntityIsStale() {
        Id a = note("one");
        EmbedWork w = one();
        assertTrue(txn(t -> t.delete("note", a)).committed());
        assertInstanceOf(Outcome.Stale.class, send(w));
        awaitPending(0);
    }

    /** An edit after the snapshot the token was compared at: the guard on the entity's row refuses the commit. */
    @Test
    void anEditAfterTheCheckIsAConflict() {
        Id a = note("one");
        EmbedWork w = one();
        Timestamp at = e.coverage(N1).position();
        edit(a, "two");
        long before = System.nanoTime();
        assertInstanceOf(Outcome.Conflict.class, send(e, at, Write.embed(w, N1, V, null), CommitOptions.none()));
        assertEquals(null, vector(a));
        assertEquals(Row.of("two"), one().sources());
        assertTrue(System.nanoTime() - before < LEASE * 500, "it waited for the lease to end");
    }

    /** A vector sent twice under one key, its entity edited between: it is owed the first one's outcome. */
    @Test
    void aVectorSentAgainAfterAnEditIsADuplicate() {
        Id a = note("one");
        EmbedWork w = one();
        CommitOptions key = CommitOptions.idempotencyKey(new byte[]{1, 2, 3});
        Outcome first = send(e, null, Write.embed(w, N1, V, null), key);
        assertInstanceOf(Outcome.Committed.class, first);
        edit(a, "two");
        assertEquals(new Outcome.Duplicate(first), send(e, null, Write.embed(w, N1, V, null), key));
        assertTrue(vector(a).stale());
    }

    /** Foreground writes: an edit never conflicts with a vector; the deletion of its entity does (P-15). */
    @Test
    void onlyADeleteConflictsWithAVector() {
        Id a = note("one");
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn d = e.begin(TxnOptions.snapshot())) {
            t.update("note", a, Row.of("two", null));
            d.delete("note", a);
            assertTrue(send(one()).committed());
            assertInstanceOf(Outcome.Conflict.class, d.commit(CommitOptions.none()));
            assertInstanceOf(Outcome.Committed.class, t.commit(CommitOptions.none()));
        }
    }

    // ---- the life cycle ----

    @Test
    void aVersionBecomesActiveOnceFilledWhileWritersGoOn() throws Exception {
        List<Id> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ids.add(note("n" + i));
        }
        String n2 = "n@v2";
        assertTrue(e.ddl(Ddl.createEmbedding(space(n2, false, EmbeddingState.BUILDING))).committed());
        String v = assertInstanceOf(Outcome.ConstraintViolated.class,
                e.ddl(Ddl.setEmbeddingState(n2, EmbeddingState.ACTIVE))).constraint();
        assertTrue(v.contains("cannot be active") && v.contains("has no current vector"), v);

        // One writer that never pauses, so some entity always lacks its vector, and one embedder.
        AtomicBoolean stop = new AtomicBoolean();
        CompletableFuture<Integer> writer = CompletableFuture.supplyAsync(() -> {
            int n = 0;
            while (!stop.get()) {
                edit(ids.get(n % ids.size()), "edit " + n++);
            }
            return n;
        });
        Set<Id> seen = new HashSet<>();
        Outcome o;
        long end = System.nanoTime() + 30_000_000_000L;
        do {
            for (EmbedWork w : e.take(n2, 4)) {
                if (send(e, null, Write.embed(w, n2, V, null), CommitOptions.none()).committed()) {
                    seen.add(w.id());
                }
            }
            o = seen.size() < ids.size() ? null : e.ddl(Ddl.setEmbeddingState(n2, EmbeddingState.ACTIVE));
            assertTrue(System.nanoTime() < end, "never active: " + e.coverage(n2) + ", " + o);
        } while (o == null || !o.committed());
        // The writer has not stopped: activating guards nothing, so no write of it conflicted.
        stop.set(true);
        assertTrue(writer.get() > 0);
        assertEquals(EmbeddingState.ACTIVE, e.embedding(n2).orElseThrow().state());

        // Not enforced, and still filled after; as the default too. Retired, it is left alone.
        note("later");
        assertTrue(!work(e, n2, 1).isEmpty());
        assertTrue(e.ddl(Ddl.setEmbeddingState(n2, EmbeddingState.DEFAULT)).committed());
        note("later still");
        assertTrue(!work(e, n2, 1).isEmpty());
        assertTrue(e.ddl(Ddl.setEmbeddingState(n2, EmbeddingState.RETIRED)).committed());
        assertRefused("is retired", () -> e.take(n2, 1));
        assertRefused("is retired", () -> e.coverage(n2));
        assertTrue(e.ddl(Ddl.dropEmbedding(n2)).committed());
        assertRefused("no embedding n@v2", () -> e.take(n2, 1));
        assertTrue(e.ddl(Ddl.createEmbedding(space(n2, false, EmbeddingState.BUILDING))).committed());
        assertTrue(!work(e, n2, 1).isEmpty(), "one made again under the key is filled from the start");
    }

    @Test
    void anEmptyVersionIsFilled() {
        assertTrue(e.ddl(Ddl.setEmbeddingState(N1, EmbeddingState.DEFAULT)).committed());
    }

    static void assertRefused(String why, org.junit.jupiter.api.function.Executable call) {
        EngineException x = assertThrows(EngineException.class, call);
        assertTrue(x.getMessage().contains(why), x.getMessage());
    }

    @Test
    void aSynchronousVersionIsNotFilledThisWay() {
        assertTrue(e.ddl(Ddl.createEmbedding(space("s@v1", true, EmbeddingState.BUILDING))).committed());
        assertRefused("is synchronous", () -> e.take("s@v1", 1));
        assertRefused("is synchronous", () -> e.coverage("s@v1"));
        assertRefused("no embedding", () -> e.take("s@v9", 1));
        assertRefused("at least one", () -> e.take(N1, 0));
    }

    // ---- roles ----

    void change(SecurityChange c) {
        assertTrue(e.security().change(c).committed());
    }

    @Test
    void takingWorkNeedsItsSourcesAndTheRightToEmbed() {
        note("one");
        change(new SecurityChange.CreateRole(Role.user("bot")));
        Engine bot = Hosts.as(e, "bot");
        assertRefused("no embedding", () -> bot.take(N1, 1));
        assertRefused("no embedding", () -> bot.coverage(N1));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.UPDATE, "note")));
        assertThrows(AccessDenied.class, () -> bot.take(N1, 1));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.SELECT, "note", "text")));
        EmbedWork w = work(bot, N1, 1).getFirst();
        assertTrue(send(bot, null, Write.embed(w, N1, V, null), CommitOptions.none()).committed());
        change(new SecurityChange.RemoveGrant(Grant.on("bot", Action.UPDATE, "note")));
        assertThrows(AccessDenied.class, () -> bot.take(N1, 1));
    }

    /** {@code EMBED} (P-12): an embedder's role writes vectors, and cannot change the text, make a row or delete one. */
    @Test
    void aRoleMayEmbedAndNotChangeTheText() {
        Id a = note("one");
        change(new SecurityChange.CreateRole(Role.user("bot")));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.EMBED, "note")));
        Engine bot = Hosts.as(e, "bot");
        assertThrows(AccessDenied.class, () -> bot.take(N1, 1), "EMBED alone does not read the text");
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.SELECT, "note", "text")));
        assertTrue(send(bot, null, Write.embed(work(bot, N1, 1).getFirst(), N1, V, null), CommitOptions.none()).committed());
        awaitPending(0);                        // its tracker follows the commit a moment later
        assertTrue(bot.coverage(N1).position().compareTo(Timestamp.ZERO) > 0);
        assertTrue(EntityTest.commit(bot, t -> t.unembed("note", a, N1)).committed());
        assertEquals(null, vector(a));
        for (Consumer<Txn> write : List.<Consumer<Txn>>of(t -> t.update("note", a, Row.of("two", null)),
                t -> t.insert("note", Row.of("new", null)), t -> t.delete("note", a))) {
            assertThrows(AccessDenied.class, () -> {
                try (Txn t = bot.begin(TxnOptions.snapshot())) {
                    write.accept(t);
                    t.commit(CommitOptions.none());
                }
            });
        }
        String why = assertThrows(AccessDenied.class, () -> {
            change(new SecurityChange.RemoveGrant(Grant.on("bot", Action.EMBED, "note")));
            bot.take(N1, 1);
        }).getMessage();
        assertTrue(why.contains("may not embed"), why);
    }

    /** Under row security {@code EMBED} reaches the rows the role reads; it has no policies of its own. */
    @Test
    void embedReachesTheRowsTheRoleReads() {
        Id[] ids = new Id[2];
        assertTrue(txn(t -> {
            ids[0] = t.insert("note", Row.of("hers", "someone"));
            ids[1] = t.insert("note", Row.of("its", "bot"));
        }).committed());
        change(new SecurityChange.CreateRole(Role.user("bot")));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.EMBED, "note")));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.SELECT, "note")));
        change(new SecurityChange.SetRowSecurity("note", true));
        change(new SecurityChange.CreatePolicy(Policy.of("note", "own", Action.SELECT, "(= owner $session.role)", null)));
        awaitPending(2);
        Engine bot = Hosts.as(e, "bot");
        List<EmbedWork> w = bot.take(N1, 9);
        assertEquals(List.of(ids[1]), w.stream().map(EmbedWork::id).toList());
        assertTrue(send(bot, null, Write.embed(w.getFirst(), N1, V, null), CommitOptions.none()).committed());
        EmbedWork hidden = work(e, N1, 1).getFirst();
        assertEquals(ids[0], hidden.id());
        assertInstanceOf(Outcome.Stale.class, send(bot, null, Write.embed(hidden, N1, V, null), CommitOptions.none()));
        assertThrows(EngineException.class, () -> EntityTest.commit(bot, t -> t.embed("note", ids[0], N1, V, null)));
        assertTrue(send(hidden).committed(), "it is good, from a role that sees the row");
        assertThrows(IllegalArgumentException.class, () -> Policy.of("note", "p", Action.EMBED, "(= owner \"x\")", null));
    }

    @Test
    void rowSecurityHandsOutOnlyRowsTheRoleReaches() {
        Id[] ids = new Id[50];
        assertTrue(txn(t -> {
            for (int i = 0; i < ids.length; i++) {
                ids[i] = t.insert("note", Row.of("n" + i, i == 47 ? "bot" : "someone"));
            }
        }).committed());
        change(new SecurityChange.CreateRole(Role.user("bot")));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.UPDATE, "note")));
        change(new SecurityChange.AddGrant(Grant.on("bot", Action.SELECT, "note")));
        change(new SecurityChange.SetRowSecurity("note", true));
        for (Action a : List.of(Action.SELECT, Action.UPDATE)) {
            change(new SecurityChange.CreatePolicy(Policy.of("note", "own_" + a.name().toLowerCase(), a,
                    "(= owner $session.role)", null)));
        }
        awaitPending(50);
        Engine bot = Hosts.as(e, "bot");
        assertEquals(List.of(ids[47]), bot.take(N1, 100).stream().map(EmbedWork::id).toList());
        List<EmbedWork> rest = e.take(N1, 100);
        assertEquals(4 - 1, rest.size(), "the owner of the store sees the rest");
        // A vector for a row it does not reach is refused as for one that is gone.
        EmbedWork hidden = rest.getFirst();
        assertInstanceOf(Outcome.Stale.class, send(bot, null, Write.embed(hidden, N1, V, null), CommitOptions.none()));
    }
}
