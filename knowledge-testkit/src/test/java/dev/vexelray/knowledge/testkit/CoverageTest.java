package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Cites;
import dev.vexelray.knowledge.testkit.kb.Cites_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.txn.EmbedSettings;
import dev.vexelray.knowledge.txn.Step;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan §1 item 7: what the engine reports of an asynchronous version's coverage, against a reading of every
 * row. Whenever it reports a version covered to C at position A, then in the snapshot at A and in one taken now, an
 * entity without its current vector had its sources changed, or its vector removed, after C and by that snapshot
 * ({@code coverage_sound}). Within a run of the engine it never falls ({@code coverage_rises}). With nothing left to
 * do, what is pending is exactly what lacks its vector, and with nothing pending the version is covered to the last
 * commit, so a tracker that reports nothing does not pass either.
 */
final class CoverageTest {

    /** Over a table stored under another, so its storage keys are not its IDs. */
    static final EmbeddingDef C1 = new EmbeddingDef("c@v1", List.of("chunk"), List.of("text"), ElementType.FLOAT32, 2,
            false, List.of(), null, EmbeddingState.BUILDING);
    /** Over two tables, the second of edges. Declared by the schema. */
    static final String META = "meta@v1";

    static final Predicate<String> COVERAGE = Step.COVERAGE::equals;
    static final Predicate<String> OTHERS = COVERAGE.negate();
    static final Vec CV = Vec.float32(1, 2);
    static final Vec MV = Vec.float16Rounded(1, 2, 3);

    final FaultyFileIO io = new FaultyFileIO();
    ManualDriver driver;
    ShardEngine e;
    int bound = 100_000;
    /** When each entity's sources changed, or its vector was removed: by version, then entity. */
    final Map<String, Map<Id, List<Timestamp>>> unsettled = new HashMap<>(Map.of(C1.key(), new HashMap<>(),
            META, new HashMap<>()));
    final Map<String, Timestamp> reported = new HashMap<>();
    Timestamp last = Timestamp.ZERO;

    void open() throws IOException {
        driver = new ManualDriver();
        e = ShardEngine.open(io, EngineTest.SETTINGS.with(new EmbedSettings(bound, 60_000_000L, 256)), driver);
        reported.clear();
    }

    void reopen() throws IOException {
        e.close();
        open();
        run(() -> {
            e.use(KbSchema.INSTANCE);
            return null;
        });
    }

    void setUp() throws IOException {
        open();
        assertTrue(run(() -> e.register(KbSchema.INSTANCE)).committed());
        assertTrue(run(() -> e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.RETIRED))).committed());
        assertTrue(run(() -> e.ddl(Ddl.createEmbedding(C1))).committed());
    }

    @AfterEach
    void close() {
        if (e != null) {
            e.close();
        }
    }

    /** Runs a blocking call on another thread, stepping every step but coverage's here until it ends. */
    <T> T run(Supplier<T> call) {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(call);
        for (int i = 0; i < 1_000_000 && !f.isDone(); i++) {
            driver.stepAll(OTHERS);
        }
        return f.join();
    }

    /** What a transaction does to vectors' currency, recorded once it commits. */
    record Unsettles(String space, Id entity) {
    }

    boolean commit(Consumer<Txn> body, List<Unsettles> of) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            body.accept(t);
            CompletableFuture<Outcome> o = t.commitAsync(CommitOptions.none());
            while (!o.isDone()) {
                driver.stepAll(Step.SEQUENCER::equals);
            }
            if (!(o.join() instanceof Outcome.Committed(Timestamp ts))) {
                return false;
            }
            last = ts;
            of.forEach(u -> unsettled.get(u.space()).computeIfAbsent(u.entity(), k -> new ArrayList<>()).add(ts));
            return true;
        }
    }

    static List<String> tables(String space) {
        return space.equals(META) ? List.of("doc", "cites") : List.of("chunk");
    }

    /** The entities without their current vector in {@code t}'s snapshot, by a reading of every row. */
    static List<Id> lacking(Txn t, String space) {
        List<Id> out = new ArrayList<>();
        for (String table : tables(space)) {
            List<Id> ids = new ArrayList<>();
            try (RowCursor c = t.scan(table)) {
                while (c.next()) {
                    ids.add(c.id());
                }
            }
            for (Id id : ids) {
                if (t.vector(table, id, space).map(v -> v.stale()).orElse(true)) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    void sound(Txn t, String space, CoverageInfo i, Timestamp at) {
        for (Id id : lacking(t, space)) {
            assertTrue(unsettled.get(space).getOrDefault(id, List.of()).stream()
                    .anyMatch(u -> u.isAfter(i.covered()) && !u.isAfter(at)), () -> i + " but at " + at + " " + id
                    + " lacks its vector, unsettled at " + unsettled.get(space).get(id));
        }
    }

    CoverageInfo check(String space) {
        CoverageInfo i = e.coverage(space);
        Timestamp before = reported.getOrDefault(space, Timestamp.ZERO);
        assertTrue(i.covered().compareTo(before) >= 0, () -> "it fell from " + before + " to " + i);
        assertTrue(i.covered().compareTo(i.position()) <= 0, i::toString);
        assertTrue(i.pending() <= bound, () -> i + " with a bound of " + bound);
        reported.put(space, i.covered());
        if (i.position().isAfter(Timestamp.ZERO)) {
            Txn at = null;
            try {
                at = e.shard().beginApplied(i.position());
            } catch (EngineException tooOld) {
                assertTrue(tooOld.getMessage().contains("further back"), tooOld.getMessage());
            }
            if (at != null) {
                try (Txn t = at) {
                    sound(t, space, i, i.position());
                }
            }
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            sound(t, space, i, t.snapshot());
        }
        return i;
    }

    /** Runs the tracker until it has nothing to do, and checks that it then knows exactly what is pending. */
    void settled(String space) {
        while (driver.stepAll(COVERAGE)) {
            check(space);
        }
        CoverageInfo i = check(space);
        int lacking;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            lacking = lacking(t, space).size();
        }
        if (i.scanning()) {
            assertTrue(i.pending() >= Math.max(1, bound / 2), () -> "it stopped scanning early: " + i);
            assertTrue(i.pending() <= lacking, () -> i + " of " + lacking);
        } else {
            assertEquals(lacking, i.pending(), i::toString);
        }
        if (lacking == 0) {
            assertFalse(i.scanning(), i::toString);
            assertEquals(i.position(), i.covered(), i::toString);
            assertTrue(i.covered().compareTo(last) >= 0, () -> i + " after a commit at " + last);
        }
    }

    // ---- random histories ----

    /** One random history's entities. */
    final class World {
        final Random r;
        final List<Ref<Doc>> docs = new ArrayList<>();
        final Map<Ref<Chunk>, Ref<Doc>> chunks = new HashMap<>();
        final Map<Ref<Cites>, List<Ref<Doc>>> cites = new HashMap<>();
        /** Each entity's text, so a write that leaves it as it was is not taken for a change of its sources. */
        final Map<Id, String> texts = new HashMap<>();
        int applied;

        World(long seed) {
            r = new Random(seed);
        }

        <T> T any(java.util.Collection<T> of) {
            return new ArrayList<>(of).get(r.nextInt(of.size()));
        }

        /** A new text for {@code id}, noting whether that changes its source. */
        String text(String space, Id id, List<Unsettles> of) {
            String text = "text " + r.nextInt(3);              // few, so sources often stay, or change back
            if (!text.equals(texts.put(id, text))) {
                of.add(new Unsettles(space, id));
            }
            return text;
        }

        /** Hands a few entities to an embedder and sends its vectors. */
        void embed(String space, int n) {
            List<Write> w = new ArrayList<>();
            for (EmbedWork x : e.take(space, n)) {
                w.add(Write.embed(x, space, space.equals(META) ? MV : CV, r.nextBoolean() ? "passage" : null));
            }
            if (!w.isEmpty()) {
                try (var s = e.stream()) {
                    CompletableFuture<Outcome> o = s.send(w);
                    while (!o.isDone()) {
                        driver.stepAll(Step.SEQUENCER::equals);
                    }
                    last = ((Outcome.Committed) o.join()).commitTs();
                    applied += w.size();
                }
            }
        }

        void act() throws IOException {
            int k = r.nextInt(100);
            if (k < 25) {
                write(1 + r.nextInt(3));
            } else if (k < 32 && !docs.isEmpty()) {
                Ref<Doc> d = any(docs);                         // and, by the rules of their references, what hangs on it
                if (commit(t -> t.delete(d), List.of())) {
                    docs.remove(d);
                    chunks.values().removeIf(d::equals);
                    cites.values().removeIf(x -> x.contains(d));
                }
            } else if (k < 40 && !chunks.isEmpty()) {
                Ref<Chunk> c = any(chunks.keySet());
                List<Unsettles> of = new ArrayList<>();
                commit(t -> {
                    if (t.vector("chunk", c.id(), C1.key()).isPresent()) {
                        of.add(new Unsettles(C1.key(), c.id()));
                    }
                    t.unembed("chunk", c.id(), C1.key());
                }, of);
            } else if (k < 60) {
                embed(r.nextBoolean() ? META : C1.key(), 1 + r.nextInt(6));
            } else if (k < 62) {
                driver.stepAll(OTHERS);
            } else if (k < 63) {
                reopen();
            } else if (k < 92) {
                driver.stepAll(COVERAGE);
            } else {
                settled(r.nextBoolean() ? META : C1.key());
            }
        }

        void write(int n) {
            List<Unsettles> of = new ArrayList<>();
            List<Runnable> then = new ArrayList<>();
            commit0(t -> {
                for (int i = 0; i < n; i++) {
                    int k = r.nextInt(6);
                    if (k == 0 || docs.isEmpty()) {
                        Ref<Doc> d = t.newRef(Doc_.TYPE);
                        t.put(new Doc(d, text(META, d.id(), of), null));
                        then.add(() -> docs.add(d));
                    } else if (k == 1) {
                        Ref<Doc> d = any(docs);
                        t.put(new Doc(d, text(META, d.id(), of), "team " + r.nextInt(3)));
                    } else if (k == 2 || k == 3 && chunks.isEmpty()) {
                        Ref<Chunk> c = t.newRef(Chunk_.TYPE);
                        Ref<Doc> d = any(docs);
                        t.put(new Chunk(c, d, text(C1.key(), c.id(), of), 0));
                        then.add(() -> chunks.put(c, d));
                    } else if (k == 3) {
                        Ref<Chunk> c = any(chunks.keySet());
                        t.put(new Chunk(c, chunks.get(c), text(C1.key(), c.id(), of), r.nextInt(9)));
                    } else {
                        Ref<Cites> c = t.newRef(Cites_.TYPE);
                        List<Ref<Doc>> ends = List.of(any(docs), any(docs));
                        t.put(new Cites(c, ends.getFirst(), ends.getLast(), text(META, c.id(), of)));
                        then.add(() -> cites.put(c, ends));
                    }
                }
            }, of);
            then.forEach(Runnable::run);
        }

        private void commit0(Consumer<Txn> body, List<Unsettles> of) {
            assertTrue(commit(body, of));
        }
    }

    /** {@code -Dknowledge.coverage.histories}: how many, each of 300 steps. */
    static final int HISTORIES = Integer.getInteger("knowledge.coverage.histories", 16);

    @Test
    void whatIsReportedHoldsOfEveryRow() throws IOException {
        int applied = 0;
        for (int h = 0; h < HISTORIES; h++) {
            long seed = 7919L * h + 1;
            bound = List.of(1, 5, 12, 100_000).get(h % 4);
            CoverageTest x = new CoverageTest();
            x.bound = bound;
            try {
                World w = x.new World(seed);
                x.setUp();
                for (int i = 0; i < 300; i++) {
                    w.act();
                    x.check(META);
                    x.check(C1.key());
                }
                // An embedder that keeps on fills any version, however small the bound.
                for (String space : List.of(META, C1.key())) {
                    for (int i = 0; ; i++) {
                        x.settled(space);
                        if (x.e.coverage(space).pending() == 0) {
                            break;
                        }
                        assertTrue(i < 1_000, "never filled: " + x.e.coverage(space));
                        w.embed(space, 8);
                    }
                }
                applied += w.applied;
            } catch (AssertionError | RuntimeException failure) {
                throw new AssertionError("seed " + seed + ", bound " + bound, failure);
            } finally {
                x.close();
            }
        }
        assertTrue(applied > 20 * HISTORIES, "only " + applied + " vectors were written");
    }

    // ---- the cases a random history of a few entities does not reach ----

    /** More changes than a step follows, and more entities than one scans: the report waits for the last of them. */
    @Test
    void aPartFollowedBatchAndAScanInProgressReportNothingNew() throws IOException {
        setUp();
        World w = new World(1);
        w.write(1);
        w.embed(META, 1);
        settled(META);
        w.embed(META, 9);
        settled(META);
        Timestamp before = e.coverage(META).covered();
        assertTrue(before.isAfter(Timestamp.ZERO));
        List<Unsettles> of = new ArrayList<>();
        assertTrue(commit(t -> {
            for (int i = 0; i < 2_500; i++) {
                Ref<Doc> d = t.newRef(Doc_.TYPE);
                t.put(new Doc(d, "many", null));
                of.add(new Unsettles(META, d.id()));
            }
        }, of));
        Timestamp first = last;
        assertEquals(before, check(META).covered(), "changes wait to be followed");
        driver.stepAll(COVERAGE);
        assertEquals(before, check(META).covered(), "1,000 of 2,500 are followed");
        driver.stepAll(COVERAGE);
        assertEquals(before, check(META).covered(), "2,000 of 2,500 are followed");
        driver.stepAll(COVERAGE);
        assertEquals(first.previous(), check(META).covered(), "all are followed, and pending since " + first);
        settled(META);

        // After a restart it starts from nothing, and reads the table a batch at a time.
        reopen();
        assertEquals(Timestamp.ZERO, check(META).covered());
        driver.stepAll(COVERAGE);
        CoverageInfo part = check(META);
        assertTrue(part.scanning() && part.pending() > 0 && part.pending() < 2_500, part::toString);
        assertEquals(Timestamp.ZERO, part.covered());
        settled(META);
        assertEquals(2_500, e.coverage(META).pending());
    }

    /**
     * A vector lands and its entity is edited before the tracker follows either: its lease does not outlive the work,
     * and it is pending since that edit, not since it first was.
     */
    @Test
    void anEntityEditedJustAfterItsVectorLandsComesRoundAtOnce() throws IOException {
        setUp();
        World w = new World(5);
        w.write(1);
        settled(META);
        w.embed(META, 1);
        Ref<Doc> d = w.docs.getFirst();
        assertTrue(commit(t -> t.put(new Doc(d, "edited since", null)), List.of(new Unsettles(META, d.id()))));
        settled(META);
        assertEquals(last.previous(), e.coverage(META).covered());
        assertEquals(List.of(d.id()), e.take(META, 9).stream().map(EmbedWork::id).toList());
    }

    /** A write to an entity a scan has passed, and one to an entity it has not reached. */
    @Test
    void writesBesideAScanAreNotMissed() throws IOException {
        bound = 8;                                              // so the scan stops at 4 pending
        setUp();
        List<Ref<Doc>> docs = new ArrayList<>();
        List<Unsettles> of = new ArrayList<>();
        assertTrue(commit(t -> {
            for (int i = 0; i < 12; i++) {
                Ref<Doc> d = t.newRef(Doc_.TYPE);
                docs.add(d);
                t.put(new Doc(d, "one", null));
                of.add(new Unsettles(META, d.id()));
            }
        }, of));
        settled(META);
        assertTrue(e.coverage(META).scanning(), "it waits part way");
        World w = new World(3);
        w.embed(META, 1);                                       // the first, which the scan has passed
        settled(META);
        for (Ref<Doc> d : List.of(docs.getFirst(), docs.getLast())) {
            assertTrue(commit(t -> t.put(new Doc(d, "two", null)), List.of(new Unsettles(META, d.id()))));
            settled(META);
        }
        for (int i = 0; e.coverage(META).covered().isBefore(last); i++) {
            assertTrue(i < 100, "never filled");
            w.embed(META, 3);
            settled(META);
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(List.of(), lacking(t, META));
        }
    }
}
