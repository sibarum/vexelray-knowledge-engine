package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.DocV2_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.testkit.kb.Meta_;
import dev.vexelray.knowledge.vector.Scoring;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.2, §7.3 and §8.1's version tests: vectors are written with their entities, with the engine's
 * coefficient and a digest of their sources; a synchronous space refuses a commit that inserts an entity or changes a
 * source without its vector, or removes one from an entity that stays; a building space becomes active only when
 * every entity has a current vector, and a writer racing that does not slip past; the default switches in one commit;
 * a retired space is not enforced and takes no vectors.
 */
final class VectorTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;
    Engine e;

    Engine open() throws IOException {
        driver = new LocalDriver();
        Engine engine = Hosts.open(io, EngineTest.SETTINGS, driver);
        open.add(engine);
        assertTrue(engine.register(KbSchema.INSTANCE).committed());
        return engine;
    }

    @AfterEach
    void close() {
        for (Engine x : open) {
            x.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Vec v1(float... f) {
        return Vec.float32(f);
    }

    static Vec v2(int seed) {
        byte[] b = new byte[8];
        for (int i = 0; i < 8; i++) {
            b[i] = (byte) (seed * 7 + i * 13);
        }
        return Vec.int8(0.01f, b);
    }

    static final Vec A = v1(1, 2, 3, 4);
    static final Vec B = v1(-1, 0, 0.5f, 2);

    /** Runs {@code body} in a transaction and commits it. */
    Outcome txn(Consumer<Txn> body) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            body.accept(t);
            return t.commit(CommitOptions.none());
        }
    }

    void committed(Consumer<Txn> body) {
        Outcome o = txn(body);
        assertTrue(o.committed(), o.toString());
    }

    String violated(Consumer<Txn> body) {
        return assertInstanceOf(Outcome.ConstraintViolated.class, txn(body)).constraint();
    }

    Ref<Doc> doc() {
        Ref<Doc>[] d = new Ref[1];
        committed(t -> {
            d[0] = t.newRef(Doc_.TYPE);
            t.put(new Doc(d[0], "Rudders", null));
        });
        return d[0];
    }

    /** A new chunk of {@code doc} with its doc@v1 vector. */
    Ref<Chunk> chunk(Ref<Doc> doc, String text, int seq) {
        Ref<Chunk>[] c = new Ref[1];
        committed(t -> {
            c[0] = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            t.put(new Chunk(c[0], doc, text, seq));
            t.embed(DocV1_.SPACE, c[0], A, "passage");
        });
        return c[0];
    }

    Optional<Embedded> read(dev.vexelray.knowledge.api.entity.Space<?> space, Ref<?> ref) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.vector(space.entity().table().name(), ref.id(), space.key());
        }
    }

    @Test
    void vectorsAreStoredWithTheirCoefficientInstructionAndDigestAndKept() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        Vec half = Vec.float16Rounded(0.5f, -1, 3);
        Vec zero = Vec.float32(0, 0, 0, 0);
        Ref<Chunk>[] c = new Ref[2];
        committed(t -> {
            c[0] = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            c[1] = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            t.put(new Chunk(c[0], d, "Ships are steered by rudders.", 0));
            t.put(new Chunk(c[1], d, "", 1));
            t.embed(DocV1_.SPACE, c[0], A, "Represent this passage");
            t.embed(DocV1_.SPACE, c[1], zero, null);
            t.embed(DocV2_.SPACE, c[0], v2(1), null);
            t.embed(Meta_.SPACE_DOC, d, half, "title");
            // Read back inside the transaction, from its own writes.
            assertEquals(Optional.of(new Embedded(A, "Represent this passage", false)), t.vector(DocV1_.SPACE, c[0]));
        });
        assertEquals(Optional.of(new Embedded(A, "Represent this passage", false)), read(DocV1_.SPACE, c[0]));
        assertEquals(Optional.of(new Embedded(zero, null, false)), read(DocV1_.SPACE, c[1]));
        assertEquals(Optional.of(new Embedded(v2(1), null, false)), read(DocV2_.SPACE, c[0]));
        assertEquals(Optional.empty(), read(DocV2_.SPACE, c[1]));
        assertEquals(Optional.of(new Embedded(half, "title", false)), read(Meta_.SPACE_DOC, d));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Row stored = t.get("$vec:doc@v1:chunk", c[0].id()).orElseThrow();
            assertEquals((double) Scoring.coefficient(A), stored.get(1), "the engine's coefficient");
            assertEquals(0.0, t.get("$vec:doc@v1:chunk", c[1].id()).orElseThrow().get(1), "a zero vector's is 0");
        }
        e.close();
        open.clear();
        e = open();
        assertEquals(Optional.of(new Embedded(A, "Represent this passage", false)), read(DocV1_.SPACE, c[0]));
        assertEquals(Optional.of(new Embedded(half, "title", false)), read(Meta_.SPACE_DOC, d));
    }

    @Test
    void embedChecksTheSpaceTheVectorAndTheEntity() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        Ref<Chunk> c = chunk(d, "text", 0);
        record Case(Consumer<Txn> write, String problem) {
        }
        for (Case k : List.of(
                new Case(t -> t.embed(DocV1_.SPACE, c, v1(1, 2, 3), null), "FLOAT32[4] vectors, not FLOAT32[3]"),
                new Case(t -> t.embed(DocV1_.SPACE, c, v2(0), null), "not INT8[8]"),
                new Case(t -> t.embed("chunk", c.id(), "doc@v9", A, null), "no embedding doc@v9"),
                new Case(t -> t.embed("doc", d.id(), "doc@v1", A, null), "does not apply to doc"),
                new Case(t -> t.embed("chunk", d.id(), "doc@v1", A, null), "is not a chunk"),
                new Case(t -> {
                    t.delete(c);
                    t.embed(DocV1_.SPACE, c, A, null);
                }, "does not exist"),
                // The vector tables are written only by embed.
                new Case(t -> t.update("$vec:doc@v1:chunk", c.id(), Row.of(new byte[16], 1.0, null, 0L)), "engine's"),
                new Case(t -> t.delete("$vec:doc@v1:chunk", c.id()), "engine's"),
                new Case(t -> t.insert("$vec:doc@v1:chunk", Row.of(new byte[16], 1.0, null, 0L)), "engine's"))) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                String v = assertThrows(EngineException.class, () -> k.write().accept(t)).getMessage();
                assertTrue(v.contains(k.problem()), v + " / " + k.problem());
            }
        }
    }

    @Test
    void aSynchronousSpaceRefusesCommitsWithoutCurrentVectors() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        String v = violated(t -> t.put(new Chunk(t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE), d, "x", 0)));
        assertTrue(v.contains("embedding doc@v1 is synchronous") && v.contains("is inserted without its vector"), v);
        Ref<Chunk> c = chunk(d, "Ships", 0);

        v = violated(t -> t.put(new Chunk(c, d, "Boats", 0)));
        assertTrue(v.contains("changes a source without its vector"), v);
        v = violated(t -> {                                   // embedded, then the source changed
            t.embed(DocV1_.SPACE, c, B, null);
            t.put(new Chunk(c, d, "Boats", 0));
        });
        assertTrue(v.contains("computed from other sources than it commits with"), v);
        committed(t -> {                                      // changed, then embedded
            t.put(new Chunk(c, d, "Boats", 0));
            t.embed(DocV1_.SPACE, c, B, null);
        });
        assertEquals(Optional.of(new Embedded(B, null, false)), read(DocV1_.SPACE, c));

        // A column that is not a source changes freely, and leaves the vector current.
        committed(t -> t.put(new Chunk(c, d, "Boats", 7)));
        assertEquals(Optional.of(new Embedded(B, null, false)), read(DocV1_.SPACE, c));

        // An entity that stays keeps its vector; one deleted loses it.
        v = violated(t -> t.unembed(DocV1_.SPACE, c));
        assertTrue(v.contains("cannot be removed while it exists"), v);
        committed(t -> {
            t.unembed(DocV1_.SPACE, c);
            t.delete(c);
        });
        Ref<Chunk> c2 = chunk(d, "Sails", 1);
        committed(t -> t.delete(d));                          // the document, its chunks and their vectors
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Optional.empty(), t.get("$vec:doc@v1:chunk", c2.id()));
            assertEquals(Optional.empty(), t.vector(DocV1_.SPACE, c2));
        }
    }

    @Test
    void aBuildingSpaceIsFilledAndBecomesActiveOnlyWhenEveryVectorIsCurrent() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        Ref<Chunk> c0 = chunk(d, "one", 0);
        Ref<Chunk> c1 = chunk(d, "two", 1);
        // doc@v2 is building: not enforced, so the chunks committed without its vectors; meta@v1 is not synchronous.
        Outcome o = e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE));
        String v = assertInstanceOf(Outcome.ConstraintViolated.class, o).constraint();
        assertTrue(v.contains("cannot be active") && v.contains("has no vector"), v);
        committed(t -> {
            t.embed(DocV2_.SPACE, c0, v2(0), null);
            t.embed(DocV2_.SPACE, c1, v2(1), null);
        });
        committed(t -> t.put(new Chunk(c1, d, "two", 2)));   // seq is a source of doc@v2, not of doc@v1
        assertTrue(read(DocV2_.SPACE, c1).orElseThrow().stale());
        assertFalse(read(DocV1_.SPACE, c1).orElseThrow().stale());
        v = assertInstanceOf(Outcome.ConstraintViolated.class,
                e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE))).constraint();
        assertTrue(v.contains("is stale"), v);
        committed(t -> t.embed(DocV2_.SPACE, c1, v2(2), null));
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE)).committed());
        assertEquals(EmbeddingState.ACTIVE, e.embedding("doc@v2").orElseThrow().state());
        // Now enforced.
        v = violated(t -> {
            Ref<Chunk> c = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            t.put(new Chunk(c, d, "three", 3));
            t.embed(DocV1_.SPACE, c, A, null);
        });
        assertTrue(v.contains("embedding doc@v2 is synchronous"), v);
        // A new active space over rows without vectors is refused, by DDL and by registration alike.
        EmbeddingDef v3 = new EmbeddingDef("doc@v3", List.of("chunk"), List.of("text"), ElementType.FLOAT32, 2, true,
                List.of(), null, EmbeddingState.ACTIVE);
        v = assertInstanceOf(Outcome.ConstraintViolated.class, e.ddl(Ddl.createEmbedding(v3))).constraint();
        assertTrue(v.contains("doc@v3 cannot be active"), v);
        v = assertInstanceOf(Outcome.ConstraintViolated.class, e.register(EmbeddingTest.spaces(v3))).constraint();
        assertTrue(v.contains("cannot register: embedding doc@v3 cannot be active"), v);
        assertEquals(Optional.empty(), e.embedding("doc@v3"));
        v = assertThrows(EngineException.class, () -> e.ddl(Ddl.createEmbedding(
                v3.withState(EmbeddingState.DEFAULT)))).getMessage();
        assertTrue(v.contains("is created BUILDING or ACTIVE, not DEFAULT"), v);
        // Building, it is created; empty tables are ready.
        assertTrue(e.ddl(Ddl.createEmbedding(v3.withState(EmbeddingState.BUILDING))).committed());
        EmbeddingDef cites = new EmbeddingDef("cites@v1", List.of("cites"), List.of(), ElementType.FLOAT32, 2, true,
                List.of(), null, EmbeddingState.ACTIVE);
        assertTrue(e.ddl(Ddl.createEmbedding(cites)).committed());
    }

    @Test
    void theDefaultSwitchesInOneCommitAndRetiredSpacesAreLeftAlone() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        Ref<Chunk> c = chunk(d, "one", 0);
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.DEFAULT)).committed());
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.DEFAULT)).committed(), "already: no change");
        committed(t -> t.embed(DocV2_.SPACE, c, v2(0), null));
        try (Txn before = e.begin(TxnOptions.snapshot())) {
            assertEquals("doc@v1", before.embedding("doc").orElseThrow().key());
            // Straight from building to default: checked, and doc@v1 demoted in the same commit.
            assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.DEFAULT)).committed());
            assertEquals("doc@v1", before.embedding("doc").orElseThrow().key(), "the old snapshot keeps its default");
            assertEquals(EmbeddingState.DEFAULT, before.embedding("doc@v1").orElseThrow().state());
        }
        try (Txn after = e.begin(TxnOptions.snapshot())) {
            assertEquals("doc@v2", after.embedding("doc").orElseThrow().key());
            assertEquals(EmbeddingState.ACTIVE, after.embedding("doc@v1").orElseThrow().state());
            assertEquals(Optional.empty(), after.embedding("meta"), "meta has no default");
            assertEquals(Optional.empty(), after.embedding("nosuch@v1"));
        }
        // The moves the life cycle does not make.
        for (EmbeddingState back : List.of(EmbeddingState.BUILDING)) {
            String v = assertThrows(EngineException.class, () -> e.ddl(Ddl.setEmbeddingState("doc@v2", back)))
                    .getMessage();
            assertTrue(v.contains("cannot go from DEFAULT to BUILDING"), v);
        }
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.RETIRED)).committed());
        for (EmbeddingState s : List.of(EmbeddingState.ACTIVE, EmbeddingState.DEFAULT, EmbeddingState.BUILDING)) {
            String v = assertThrows(EngineException.class, () -> e.ddl(Ddl.setEmbeddingState("doc@v1", s)))
                    .getMessage();
            assertTrue(v.contains("cannot go from RETIRED"), v);
        }
        assertThrows(EngineException.class, () -> e.ddl(Ddl.setEmbeddingState("doc@v9", EmbeddingState.ACTIVE)));
        // Retired: takes no vectors, and is not enforced (doc@v2 now is).
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            String v = assertThrows(EngineException.class, () -> t.embed(DocV1_.SPACE, c, B, null)).getMessage();
            assertTrue(v.contains("doc@v1 is retired"), v);
        }
        committed(t -> {
            Ref<Chunk> n = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            t.put(new Chunk(n, d, "two", 1));
            t.embed(DocV2_.SPACE, n, v2(1), null);
        });
        committed(t -> t.unembed(DocV1_.SPACE, c));
    }

    @Test
    void aWriterThatBeganBeforeASpaceWasEnforcedDoesNotSlipPast() throws IOException {
        e = open();
        Ref<Doc> d = doc();
        try (Txn writer = e.begin(TxnOptions.snapshot())) {
            Ref<Chunk> c = writer.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
            writer.put(new Chunk(c, d, "late", 0));
            writer.embed(DocV1_.SPACE, c, A, null);           // doc@v2 is building at its snapshot
            assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE)).committed());
            Outcome o = writer.commit(CommitOptions.none());
            assertFalse(o.committed(), "committed a chunk without its doc@v2 vector after doc@v2 became active: " + o);
        }
    }

    /**
     * The other order, forced with a manual driver: a writer's commit is queued, the activation reads the chunks
     * without it and queues behind it, and the writer, ranked first, commits first, above the activation's read. Only
     * the guard on that read refuses the activation.
     */
    @Test
    void anActivationDoesNotMissAWriterThatCommitsAfterItsRead() throws Exception {
        ManualDriver d = new ManualDriver();
        e = ShardEngine.open(io, EngineTest.SETTINGS, d);
        open.add(e);
        CompletableFuture<Outcome> registered = CompletableFuture.supplyAsync(() -> e.register(KbSchema.INSTANCE));
        BuildTest.stepUntil(d, registered, io);
        assertTrue(registered.join().committed());
        Ref<Doc> doc;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            doc = t.newRef(Doc_.TYPE);
            t.put(new Doc(doc, "Rudders", null));
            CompletableFuture<Outcome> o = t.commitAsync(CommitOptions.none());
            BuildTest.stepUntil(d, o, io);
            assertTrue(o.join().committed());
        }
        // COMMIT_PRIORITY ranks the writer first in the batch it shares with the activation, whose snapshot is newer.
        Txn writer = e.begin(new TxnOptions(dev.vexelray.knowledge.api.Isolation.SNAPSHOT, null, false, true));
        Ref<Chunk> c = writer.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
        CompletableFuture<Outcome> written = CompletableFuture.supplyAsync(() -> {     // each claims, so is stepped
            writer.put(new Chunk(c, doc, "late", 0));
            writer.embed(DocV1_.SPACE, c, A, null);
            return null;
        });
        BuildTest.stepUntil(d, written, io);
        written.join();
        CompletableFuture<Outcome> wrote = writer.commitAsync(CommitOptions.none());     // queued, not yet sequenced
        CompletableFuture<Outcome> activated = new CompletableFuture<>();
        Thread ddl = new Thread(() -> {
            try {
                activated.complete(e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE)));
            } catch (RuntimeException x) {
                activated.completeExceptionally(x);
            }
        });
        ddl.start();
        for (int i = 0; i < 400 && ddl.getState() != Thread.State.TIMED_WAITING; i++) {
            Thread.sleep(5);                                  // until it has read and is waiting for its outcome
        }
        Thread.sleep(20);
        BuildTest.stepUntil(d, activated, io);
        ddl.join();
        assertTrue(wrote.join().committed(), wrote.join().toString());
        Outcome o = activated.join();
        assertFalse(o.committed(), "doc@v2 became active with a chunk that has no vector in it");
        writer.close();
    }

    @Test
    void activationAndAWriterDoNotBothCommit() throws Exception {
        e = open();
        int both = 0;
        for (int i = 0; i < 40; i++) {
            Ref<Doc> d = doc();                               // no chunks yet: the space is ready until one is written
            String key = "r" + i + "@v1";
            assertTrue(e.ddl(Ddl.createEmbedding(new EmbeddingDef(key, List.of("chunk"), List.of("text"),
                    ElementType.FLOAT32, 4, true, List.of(), null, EmbeddingState.BUILDING))).committed());
            CompletableFuture<Boolean> write = CompletableFuture.supplyAsync(() -> txn(t -> {
                Ref<Chunk> c = t.newRef(dev.vexelray.knowledge.testkit.kb.Chunk_.TYPE);
                t.put(new Chunk(c, d, "racing", 0));
                t.embed(DocV1_.SPACE, c, A, null);
            }).committed());
            CompletableFuture<Boolean> activate = CompletableFuture.supplyAsync(() ->
                    GraphTest.attempt(e, Ddl.setEmbeddingState(key, EmbeddingState.ACTIVE)));
            boolean wrote = write.get();
            boolean activated = activate.get();
            both += wrote && activated ? 1 : 0;
            assertTrue(e.ddl(Ddl.setEmbeddingState(key, EmbeddingState.RETIRED)).committed());
            committed(t -> t.delete(d));
        }
        assertEquals(0, both, "an active space with a chunk that has no vector in it");
    }
}
