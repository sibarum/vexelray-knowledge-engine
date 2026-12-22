package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.5 and §7.6, the HNSW index kept current, driven by hand so the index can be held behind: a search
 * by the graph gives what a flat search gives at the same snapshot, whether its changes are in the graph or still in
 * the pending tail; an old snapshot keeps finding the versions it sees; the transaction's own vectors count; a space
 * whose index is not built yet is searched flat, and the audit says so.
 */
final class HnswTest {

    final FaultyFileIO io = new FaultyFileIO();
    final HeldForce held = new HeldForce(io);
    final ManualDriver driver = new ManualDriver();
    ShardEngine e;
    final List<Ref<Chunk>> c = new ArrayList<>();

    static final Predicate<String> ALL = name -> true;
    static final Predicate<String> NOT_VECTORS = name -> !name.equals("vectors");
    static final Vec Q = Vec.float32(1, 0, 0, 0);

    @AfterEach
    void close() {
        if (e != null) {
            e.close();
        }
    }

    /** Runs a blocking call on another thread, stepping {@code which} steps here until it ends. */
    <T> T run(Supplier<T> call, Predicate<String> which) {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(call);
        for (int i = 0; i < 1_000_000 && !f.isDone(); i++) {
            driver.stepAll(which);
        }
        return f.join();
    }

    Outcome commit(Consumer<Txn> body, Predicate<String> which) {
        Txn t = e.begin(TxnOptions.snapshot());
        body.accept(t);
        CompletableFuture<Outcome> o = t.commitAsync(CommitOptions.none());
        for (int i = 0; i < 1_000_000 && !o.isDone(); i++) {
            driver.stepAll(which);
        }
        t.close();
        return o.join();
    }

    static String nearest(String space, String mode, int k) {
        return "(nearest (scan chunk c) c " + space + " " + mode + " (vec float32 4 \""
                + Base64.getEncoder().encodeToString(Q.encoded()) + "\") " + k + " s)";
    }

    List<Integer> chunks(QueryResult r) {
        List<Integer> out = new ArrayList<>();
        int column = r.columns().indexOf("c.id");
        for (List<Object> row : r.rows().stream().map(x -> java.util.Arrays.asList(x.get(column))).toList()) {
            out.add(c.indexOf(Ref.of((Id) row.getFirst())));
        }
        return out;
    }

    /** The query at {@code t}'s snapshot by the default plan, checked against the forced flat input there. */
    QueryResult checked(Txn t, Txn flat, String ir) {
        QueryResult got = t.query(IrText.parseRel(ir));
        QueryResult want = flat.query(IrText.parseRel(ir));
        assertEquals(want.rows(), got.rows(), ir);
        return got;
    }

    Ref<Doc> doc;

    void setUp() throws java.io.IOException {
        e = ShardEngine.open(held, EngineTest.SETTINGS, driver);
        assertTrue(run(() -> e.register(KbSchema.INSTANCE), ALL).committed());
        c.add(null);
        assertTrue(commit(t -> {
            doc = t.newRef(Doc_.TYPE);
            t.put(new Doc(doc, "Rudders", null));
            float[][] vecs = {{1, 0, 0, 0}, {2, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 0, 0}, {-1, 0, 0, 0}, {1, 1, 0, 0}};
            for (float[] v : vecs) {
                Ref<Chunk> ref = t.newRef(Chunk_.TYPE);
                c.add(ref);
                t.put(new Chunk(ref, doc, "chunk", c.size() - 1));
                t.embed(DocV1_.SPACE, ref, Vec.float32(v), null);
            }
        }, ALL).committed());
        driver.runUntilIdle();
    }

    @Test
    void theGraphAndItsTailGiveWhatFlatGivesAtEachSnapshot() throws java.io.IOException {
        setUp();
        String ir = nearest("doc@v1", "cosine", 3);
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            assertTrue(t.explain(IrText.parseRel(ir)).toString().startsWith(
                    "nearest c doc@v1 cosine k 3 by hnsw cosine ef 128 as s"), t.explain(IrText.parseRel(ir)).toString());
            QueryResult r = checked(t, flat, ir);
            assertEquals(List.of(1, 2, 6), chunks(r));
            assertEquals(List.of("doc@v1 cosine hnsw cosine ef 128: 5 scored, tail 0"), r.audit().vectors());
        }
        Txn old = e.begin(TxnOptions.snapshot());
        Txn oldFlat = e.begin(TxnOptions.trustedAt(old.snapshot()), cs -> 0);
        // Changes the graph has not taken yet: c1 turned away, c2 deleted, c7 new and near.
        Ref<Chunk>[] c7 = new Ref[1];
        assertTrue(commit(t -> {
            t.embed(DocV1_.SPACE, c.get(1), Vec.float32(0, 0, 0, -1), null);
            t.delete(c.get(2));
            c7[0] = t.newRef(Chunk_.TYPE);
            t.put(new Chunk(c7[0], doc, "chunk", 7));
            t.embed(DocV1_.SPACE, c7[0], Vec.float32(3, 0.1f, 0, 0), null);
        }, NOT_VECTORS).committed());
        c.add(c7[0]);
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = checked(t, flat, ir);
            assertEquals(List.of(7, 6, 1), chunks(r));          // c1 now ties c3 at cosine 0: the lower ID
            assertTrue(r.audit().vectors().getFirst().endsWith("tail 3"), r.audit().vectors().toString());
        }
        assertEquals(List.of(1, 2, 6), chunks(checked(old, oldFlat, ir)), "the old snapshot, by the graph");
        // Once the graph has them: no tail, the same answers; the old snapshot still finds its versions.
        driver.runUntilIdle();
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = checked(t, flat, ir);
            assertEquals(List.of(7, 6, 1), chunks(r));          // c1 now ties c3 at cosine 0: the lower ID
            assertTrue(r.audit().vectors().getFirst().endsWith("tail 0"), r.audit().vectors().toString());
        }
        assertEquals(List.of(1, 2, 6), chunks(checked(old, oldFlat, ir)), "superseded versions still route and answer");
        old.close();
        oldFlat.close();
        // The transaction's own vectors are in its tail: c4, a zero vector the cosine graph never held, now near.
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.embed(DocV1_.SPACE, c.get(4), Vec.float32(9, 0, 0, 0), null);
            QueryResult r = t.query(IrText.parseRel(ir));
            assertEquals(List.of(4, 7, 6), chunks(r));
            assertTrue(r.audit().vectors().getFirst().endsWith("tail 1"), r.audit().vectors().toString());
        }
    }

    /**
     * While a commit's force is under way, a read waits only if that commit writes what it reads (the model's {@code
     * canServe}): the catalog and an unrelated table are read at once. A search by the graph reads no key it could be
     * served by, so it must ask for the vectors itself: it waits, and then finds the new one in the tail.
     */
    @Test
    void aSearchWaitsForAForceThatBringsVectorsAndOtherReadsDoNot() throws Exception {
        setUp();
        HeldForce.Hold hold = held.next();
        Ref<Chunk>[] c7 = new Ref[1];
        CompletableFuture<Outcome> commit = CompletableFuture.supplyAsync(() -> commit(t -> {
            c7[0] = t.newRef(Chunk_.TYPE);
            t.put(new Chunk(c7[0], doc, "chunk", 7));
            t.embed(DocV1_.SPACE, c7[0], Vec.float32(3, 0.1f, 0, 0), null);
        }, NOT_VECTORS));
        try {
            assertTrue(hold.reached().await(30, TimeUnit.SECONDS), "the commit is in its force");
            CompletableFuture<Boolean> others = CompletableFuture.supplyAsync(() -> {
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    return e.table("chunk").isPresent() && t.get("doc", doc.id()).isPresent();
                }
            });
            assertTrue(others.get(30, TimeUnit.SECONDS), "read during the force");
            Txn t = e.begin(TxnOptions.snapshot());
            CompletableFuture<QueryResult> search = CompletableFuture.supplyAsync(
                    () -> t.query(IrText.parseRel(nearest("doc@v1", "cosine", 3))));
            assertThrows(TimeoutException.class, () -> search.get(300, TimeUnit.MILLISECONDS), "the search waits");
            hold.release().countDown();
            assertTrue(commit.get(30, TimeUnit.SECONDS).committed());
            c.add(c7[0]);
            QueryResult r = search.get(30, TimeUnit.SECONDS);
            assertEquals(List.of(1, 2, 7), chunks(r));
            assertEquals(List.of("doc@v1 cosine hnsw cosine ef 128: 6 scored, tail 1"), r.audit().vectors());
            t.close();
        } finally {
            hold.release().countDown();
        }
    }

    /**
     * A zero vector has no place in a cosine graph but has a score under {@code l2} and {@code dot}: a search in
     * those modes through the graph, by over-fetch, finds it as flat does; a cosine search does not score it; a zero
     * query, which the graph cannot order, falls back to flat.
     */
    @Test
    void aZeroVectorIsFoundThroughAGraphOfAnotherMetric() throws java.io.IOException {
        setUp();
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            String l2 = nearest("doc@v1", "l2", 3);
            assertTrue(t.explain(IrText.parseRel(l2)).toString().startsWith(
                    "nearest c doc@v1 l2 k 3 by hnsw cosine ef 128 over-fetch 12 as s"),
                    t.explain(IrText.parseRel(l2)).toString());
            QueryResult r = checked(t, flat, l2);
            assertEquals(List.of(1, 2, 4), chunks(r));          // c2, c4 and c6 tie at 1: the lower IDs
            assertEquals(List.of("doc@v1 l2 hnsw cosine ef 128 over-fetch 12: 6 scored, tail 0"), r.audit().vectors());
            String dot = "(nearest (scan chunk c) c doc@v1 dot (vec float32 4 \""
                    + Base64.getEncoder().encodeToString(Vec.float32(-1, 0, 0, 0).encoded()) + "\") 3 s)";
            assertEquals(List.of(5, 3, 4), chunks(checked(t, flat, dot)));      // 1, then c3 and c4 at 0
            assertTrue(checked(t, flat, nearest("doc@v1", "cosine", 3)).audit().vectors().getFirst()
                    .endsWith(": 5 scored, tail 0"), "a cosine search scores the zero vector not at all");
            String zero = "(nearest (scan chunk c) c doc@v1 l2 (vec float32 4 \""
                    + Base64.getEncoder().encodeToString(Vec.float32(0, 0, 0, 0).encoded()) + "\") 2 s)";
            r = checked(t, flat, zero);
            assertEquals(List.of(4, 1), chunks(r));
            assertTrue(r.audit().vectors().getFirst().contains("fell back to flat input"), r.audit().vectors()
                    .toString());
        }
    }

    @Test
    void aSpaceWhoseGraphIsNotBuiltIsSearchedFlat() throws java.io.IOException {
        setUp();
        EmbeddingDef v9 = new EmbeddingDef("doc@v9", List.of("chunk"), List.of(), ElementType.FLOAT32, 4, false,
                List.of(EmbeddingDef.Hnsw.of(ScoreMode.L2)), null, EmbeddingState.BUILDING);
        assertTrue(run(() -> e.ddl(Ddl.createEmbedding(v9)), NOT_VECTORS).committed());
        assertTrue(commit(t -> {
            for (int i = 1; i <= 6; i++) {
                t.embed("chunk", c.get(i).id(), "doc@v9", Vec.float32(i, 0, 0, 0), null);
            }
        }, NOT_VECTORS).committed());
        String ir = nearest("doc@v9", "l2", 2);
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = checked(t, flat, ir);
            assertEquals(List.of(1, 2), chunks(r));
            assertEquals(List.of("doc@v9 l2 hnsw l2 ef 128, fell back to flat input: no index at this snapshot: 6 scored"),
                    r.audit().vectors().stream().map(l -> l.replaceFirst(", covered to [0-9.]+, 0 of 2 stale$", ""))
                            .toList(), "an asynchronous version's line ends with its coverage");
        }
        driver.runUntilIdle();
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = checked(t, flat, ir);
            assertTrue(r.audit().vectors().getFirst().startsWith("doc@v9 l2 hnsw l2 ef 128: "), r.audit().vectors()
                    .toString());
        }
        // A filter that leaves fewer than k: all of them, by the fallback.
        String few = "(nearest (filter (scan chunk c) (= c.seq 3)) c doc@v9 l2 (vec float32 4 \""
                + Base64.getEncoder().encodeToString(Q.encoded()) + "\") 2 s)";
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = checked(t, flat, few);
            assertEquals(List.of(3), chunks(r));
            assertTrue(r.audit().vectors().getFirst().contains("fell back to flat input: 1 of 2 found"),
                    r.audit().vectors().toString());
        }
    }
}
