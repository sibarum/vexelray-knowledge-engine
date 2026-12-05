package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.txn.CheckpointPolicy;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.5, §7.6 and §8.3, the vector index files: an index is checkpointed after its build and as changes
 * come; a restart loads it from its file and catches it up from the log the file holds back, whatever was flushed
 * meanwhile; a damaged or missing file is rebuilt from the rows; a dropped space forgets its file. Each time the
 * graphs hold exactly the vectors the rows hold, and search as flat does.
 */
final class VectorFileTest {

    static final ShardSettings SETTINGS = EngineTest.SETTINGS.with(new CheckpointPolicy(40, Long.MAX_VALUE));

    /** A third space beside doc@v1 and doc@v2, of two indexes of its own. */
    static final EmbeddingDef V9 = new EmbeddingDef("doc@v9", List.of("chunk"), List.of(), ElementType.FLOAT32, 4,
            false, List.of(EmbeddingDef.Hnsw.of(ScoreMode.L2), EmbeddingDef.Hnsw.of(ScoreMode.DOT)), null,
            EmbeddingState.BUILDING);

    static final Predicate<String> ALL = name -> true;
    static final Predicate<String> NOT_VECTORS = name -> !name.equals("vectors");

    final FaultyFileIO io = new FaultyFileIO();
    final Random r = new Random(42);
    ManualDriver driver;
    ShardEngine e;
    final List<Ref<Chunk>> chunks = new ArrayList<>();

    @AfterEach
    void close() {
        if (e != null) {
            e.close();
        }
    }

    void open() throws IOException {
        if (e != null) {
            e.close();
        }
        driver = new ManualDriver();
        e = ShardEngine.open(io, SETTINGS, driver);
    }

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

    Vec random() {
        return random(r);
    }

    static Vec random(Random r) {
        return Vec.float32((float) r.nextGaussian(), (float) r.nextGaussian(), (float) r.nextGaussian(),
                1 + r.nextFloat());
    }

    void setUp() throws IOException {
        open();
        assertTrue(run(() -> e.register(KbSchema.INSTANCE), ALL).committed());
        assertTrue(run(() -> e.ddl(Ddl.createEmbedding(V9)), ALL).committed());
        assertTrue(commit(t -> {
            Ref<Doc> doc = t.newRef(Doc_.TYPE);
            t.put(new Doc(doc, "Rudders", null));
            for (int i = 0; i < 30; i++) {
                Ref<Chunk> ref = t.newRef(Chunk_.TYPE);
                chunks.add(ref);
                t.put(new Chunk(ref, doc, "chunk", i));
                t.embed(DocV1_.SPACE, ref, random(), null);
                t.embed("chunk", ref.id(), "doc@v9", random(), null);
            }
        }, ALL).committed());
        driver.runUntilIdle();
    }

    /** {@code n} commits re-embedding and removing vectors, the vector step held back or not. */
    void churn(int n, Predicate<String> which) {
        for (int i = 0; i < n; i++) {
            assertTrue(commit(t -> {
                Ref<Chunk> c = chunks.get(r.nextInt(chunks.size()));
                t.embed(DocV1_.SPACE, c, random(), null);
                if (r.nextInt(4) == 0) {
                    t.unembed("chunk", c.id(), "doc@v9");
                } else {
                    t.embed("chunk", c.id(), "doc@v9", random(), null);
                }
            }, which).committed());
        }
    }

    /** Every graph holds exactly the vectors the rows hold now, and a search by it gives what flat gives. */
    void check() {
        driver.runUntilIdle();
        check(e, "");
    }

    static void check(ShardEngine e, String what) {
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = e.begin(TxnOptions.snapshot(), cs -> 0)) {
            List<Id> ids = new ArrayList<>(EntityCrashTest.ids(t, "chunk"));
            for (String[] g : new String[][] {{"doc@v1", "COSINE"}, {"doc@v9", "L2"}, {"doc@v9", "DOT"}}) {
                if (e.embedding(g[0]).isEmpty()) {
                    continue;                                    // not created before a crash
                }
                Map<Id, float[]> rows = new HashMap<>();
                for (Id id : ids) {
                    t.vector("chunk", id, g[0]).ifPresent(v -> rows.put(id, v.vec().widened()));
                }
                Map<Id, float[]> graph = e.shard().vectors().visible(g[0], "chunk", ScoreMode.valueOf(g[1]),
                        t.snapshot());
                assertNotNull(graph, what + g[0] + " " + g[1] + " is not ready");
                assertEquals(rows.keySet(), graph.keySet(), what + g[0] + " " + g[1] + ": its entities");
                for (Map.Entry<Id, float[]> x : rows.entrySet()) {
                    assertTrue(Arrays.equals(x.getValue(), graph.get(x.getKey())), what + g[0] + " " + g[1] + ": "
                            + x.getKey());
                }
                String mode = g[1].toLowerCase(java.util.Locale.ROOT);
                String ir = "(nearest (scan chunk c) c " + g[0] + " " + mode + " (vec float32 4 \""
                        + Base64.getEncoder().encodeToString(Vec.float32(1, 0.5f, 0, 1).encoded()) + "\") 5 s)";
                assertEquals(flat.query(IrText.parseRel(ir)).rows(), t.query(IrText.parseRel(ir)).rows(), what + ir);
            }
        }
    }

    List<String> indexFiles() throws IOException {
        return io.list().stream().filter(n -> n.startsWith("vix-")).sorted().toList();
    }

    @Test
    void aRestartLoadsTheIndexesFromTheirFiles() throws IOException {
        setUp();
        assertEquals(3, e.shard().vectors().builds());
        assertEquals(3, indexFiles().size(), "one file per space and table (doc@v1, v2, v9), after its build");
        churn(100, ALL);                                         // checkpoints every 40 changes as they come
        check();
        List<String> before = indexFiles();
        open();
        check();
        assertEquals(3, e.shard().vectors().loads());
        assertEquals(0, e.shard().vectors().builds());
        assertEquals(before, indexFiles(), "loading writes nothing");
        churn(10, ALL);
        check();
    }

    @Test
    void aLoadedIndexCatchesUpFromTheLogItHoldsBack() throws IOException {
        setUp();
        List<String> files = indexFiles();
        churn(300, NOT_VECTORS);                                 // flushed and rolled, the indexes held back
        assertEquals(files, indexFiles(), "no checkpoint while held back");
        open();
        check();
        assertEquals(3, e.shard().vectors().loads());
        assertEquals(0, e.shard().vectors().builds());
        assertNotEquals(files, indexFiles(), "checkpointed again after catching up");
        open();
        check();
        assertEquals(3, e.shard().vectors().loads());
    }

    @Test
    void aDamagedOrMissingFileIsRebuiltFromTheRows() throws IOException {
        setUp();
        churn(20, ALL);
        driver.runUntilIdle();
        e.close();
        e = null;
        String damaged = indexFiles().getFirst();
        byte[] bytes = io.readAll(damaged);
        bytes[bytes.length / 2] ^= 0x01;
        io.delete(damaged);
        try (AppendFile f = io.create(damaged)) {
            f.append(bytes);
            f.force();
        }
        open();
        check();
        assertEquals(2, e.shard().vectors().loads());
        assertEquals(1, e.shard().vectors().builds());
        assertTrue(!indexFiles().contains(damaged), "replaced after the rebuild");
        e.close();
        e = null;
        for (String f : indexFiles()) {
            io.delete(f);
        }
        open();
        check();
        assertEquals(0, e.shard().vectors().loads());
        assertEquals(3, e.shard().vectors().builds());
    }

    /**
     * The first checkpoint after a build, taken with changes still pending whose log the flusher would have let go:
     * nothing else holds the log there, so the pin must have kept it, or the file names a catch-up that is gone.
     */
    @Test
    void aFirstCheckpointWithChangesPendingFindsItsLog() throws IOException {
        open();
        assertTrue(run(() -> e.ddl(Ddl.createTable(dev.vexelray.knowledge.api.TableDef.builder("solo")
                .column("x", dev.vexelray.knowledge.api.ColumnType.TEXT).build())), NOT_VECTORS).committed());
        assertTrue(run(() -> e.ddl(Ddl.createEmbedding(new EmbeddingDef("solo@v1", List.of("solo"), List.of(),
                ElementType.FLOAT32, 4, false, List.of(EmbeddingDef.Hnsw.of(ScoreMode.L2)), null,
                EmbeddingState.BUILDING))), NOT_VECTORS).committed());
        List<Id> rows = new ArrayList<>();
        assertTrue(commit(t -> {
            for (int i = 0; i < 20; i++) {
                Id id = t.insert("solo", dev.vexelray.knowledge.api.Row.of("s" + i));
                rows.add(id);
                t.embed("solo", id, "solo@v1", random(), null);
            }
        }, NOT_VECTORS).committed());
        assertTrue(driver.stepAll(name -> name.equals("vectors")));     // the catalog and the build: no file yet
        assertEquals(List.of(), indexFiles());
        for (int i = 0; i < 3_000; i++) {                                // batches behind, flushed and rolled
            Id id = rows.get(r.nextInt(rows.size()));
            assertTrue(commit(t -> t.embed("solo", id, "solo@v1", random(), null), NOT_VECTORS).committed());
        }
        driver.stepAll(name -> name.equals("vectors"));                 // a batch, then the checkpoint
        assertEquals(1, indexFiles().size());
        open();
        driver.runUntilIdle();
        assertEquals(1, e.shard().vectors().loads());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Map<Id, float[]> graph = e.shard().vectors().visible("solo@v1", "solo", ScoreMode.L2, t.snapshot());
            assertNotNull(graph);
            assertEquals(new java.util.HashSet<>(rows), graph.keySet());
            for (Id id : rows) {
                assertTrue(Arrays.equals(t.vector("solo", id, "solo@v1").orElseThrow().vec().widened(),
                        graph.get(id)), id.toString());
            }
        }
    }

    @Test
    void aDroppedSpaceForgetsItsFile() throws IOException {
        setUp();
        assertEquals(3, indexFiles().size());
        assertTrue(run(() -> e.ddl(Ddl.dropEmbedding("doc@v9")), ALL).committed());
        driver.runUntilIdle();
        assertEquals(2, indexFiles().size());
        open();
        driver.runUntilIdle();
        assertEquals(2, e.shard().vectors().loads());
        assertEquals(2, indexFiles().size());
    }
}
