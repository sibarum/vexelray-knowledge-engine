package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.SpaceType;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.client.Embedder;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.EmbedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The client's embedder (slice 6 plan §6.7), over whatever engine the host gives. */
final class EmbedderTest {

    static final String N1 = EmbedWorkTest.N1;
    static final SpaceType SPACE = () -> EmbedWorkTest.space(N1, false, EmbeddingState.BUILDING);

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine e;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS.with(new EmbedSettings(1_000, 300_000, 64)), driver);
        assertTrue(e.ddl(Ddl.createTable(EmbedWorkTest.NOTE)).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(SPACE.embedding())).committed());
    }

    @AfterEach
    void close() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    Id note(String text) {
        Id[] id = new Id[1];
        assertTrue(EntityTest.commit(e, t -> id[0] = t.insert("note", Row.of(text, null))).committed());
        return id[0];
    }

    static Vec model(String text) {
        return Vec.float32(1 + text.length(), text.hashCode() % 1000);
    }

    static List<Vec> model(List<String> texts) {
        return texts.stream().map(EmbedderTest::model).toList();
    }

    static void step(Embedder m, BooleanSupplier until) {
        for (long end = System.nanoTime() + 20_000_000_000L; !until.getAsBoolean(); ) {
            assertTrue(System.nanoTime() < end, "landed " + m.landed() + ", refused " + m.refused() + ", failed "
                    + m.failed());
            if (!m.step()) {
                Thread.onSpinWait();
            }
        }
    }

    Embedded vector(Id id) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.vector("note", id, N1).orElse(null);
        }
    }

    @Test
    void itFillsTheVersion() {
        List<Id> ids = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            ids.add(note("text " + i));
        }
        List<Integer> batches = new ArrayList<>();
        try (Embedder m = Embedder.of(e, SPACE, texts -> {
            batches.add(texts.size());
            return model(texts);
        }).batch(16).instruction("as is")) {
            step(m, () -> m.landed() == 100);
            assertEquals(0, m.failed());
            assertEquals(0, m.inFlight());
        }
        assertTrue(batches.stream().allMatch(n -> n <= 16), batches::toString);
        try (Txn t = e.begin(TxnOptions.snapshot().covering(N1))) {
            for (int i = 0; i < 100; i++) {
                Embedded v = t.vector("note", ids.get(i), N1).orElseThrow();
                assertEquals(model("text " + i), v.vec());
                assertEquals("as is", v.instruction());
                assertFalse(v.stale());
            }
        }
    }

    /** One text the model cannot embed keeps no vector from the others, and is told each time it comes round. */
    @Test
    void aTextTheModelCannotEmbedStarvesNoOther() {
        List<Id> good = new ArrayList<>();
        Id bad = null;
        for (int i = 0; i < 12; i++) {
            if (i == 5) {
                bad = note("poison");
            }
            good.add(note("good " + i));
        }
        Id poison = bad;
        List<String> told = new ArrayList<>();
        boolean[] cured = new boolean[1];
        try (Embedder m = Embedder.of(e, SPACE, texts -> {
            if (!cured[0] && texts.contains("poison")) {
                throw new IllegalStateException("cannot embed that");
            }
            return model(texts);
        }).onFailure((w, times, why) -> {
            assertEquals(poison, w.id());
            assertEquals(Row.of("poison"), w.sources());
            told.add(times + " " + why.getMessage());
        })) {
            step(m, () -> m.landed() == 12 && told.size() == 3);
            good.forEach(id -> assertEquals(false, vector(id).stale()));
            assertEquals(null, vector(poison));
            assertEquals(List.of("1 cannot embed that", "2 cannot embed that", "3 cannot embed that"), told);
            assertEquals(3, m.failed());
            cured[0] = true;
            step(m, () -> m.landed() == 13);
            // Its count begins again once a vector landed.
            cured[0] = false;
            assertTrue(EntityTest.commit(e, t -> t.update("note", poison, Row.of("other", null))).committed());
            step(m, () -> m.landed() == 14);
            assertTrue(EntityTest.commit(e, t -> t.update("note", poison, Row.of("poison", null))).committed());
            step(m, () -> told.size() == 4);
            assertEquals("1 cannot embed that", told.getLast());
        }
    }

    /** What a model gives that is no vector of the version's is a failure, whatever it is, and never written. */
    @Test
    void whatIsNotAVectorForEachTextIsAFailure() {
        Id a = note("one");
        List<String> told = new ArrayList<>();
        for (List<Vec> given : java.util.Arrays.asList(null, List.<Vec>of(), List.of(model("x"), model("y")),
                java.util.Collections.<Vec>singletonList(null), List.of(Vec.float32(1)), List.of(Vec.int8(1, (byte) 1,
                        (byte) 2)))) {
            try (Embedder m = Embedder.of(e, SPACE, texts -> given)
                    .onFailure((w, times, why) -> told.add(why.getMessage()))) {
                step(m, () -> m.failed() == 1);
                assertEquals(0, m.landed());
            }
        }
        assertEquals(6, told.size());
        assertEquals("the model gave nothing for 1 entities", told.get(0));
        assertEquals("the model gave 2 vectors for 1 entities", told.get(2));
        assertTrue(told.get(4).contains("1 FLOAT32, and embedding n@v1 holds 2 FLOAT32"), told.get(4));
        assertEquals(null, vector(a));
    }

    @Test
    void aTextChangedWhileTheModelRanComesRoundAgain() {
        Id a = note("one");
        boolean[] changed = new boolean[1];
        try (Embedder m = Embedder.of(e, SPACE, texts -> {
            if (!changed[0]) {
                changed[0] = true;
                assertTrue(EntityTest.commit(e, t -> t.update("note", a, Row.of("two", null))).committed());
            }
            return model(texts);
        })) {
            step(m, () -> m.landed() == 1);
            assertEquals(1, m.refused());
            assertEquals(0, m.failed());
        }
        assertEquals(model("two"), vector(a).vec());
        assertFalse(vector(a).stale());
    }

    @Test
    void itSaysWhatItCannotFill() {
        SpaceType sync = () -> EmbedWorkTest.space("s@v1", true, EmbeddingState.BUILDING);
        EmbedWorkTest.assertRefused("is synchronous", () -> Embedder.of(e, sync, EmbedderTest::model));
        TableDef pair = TableDef.builder("pair").column("a", ColumnType.TEXT).column("n", ColumnType.INT4).build();
        assertTrue(e.ddl(Ddl.createTable(pair)).committed());
        SpaceType two = () -> new EmbeddingDef("p@v1", List.of("pair"), List.of("a", "n"), ElementType.FLOAT32, 2, false,
                List.of(), null, EmbeddingState.BUILDING);
        SpaceType number = () -> new EmbeddingDef("p@v1", List.of("pair"), List.of("n"), ElementType.FLOAT32, 2, false,
                List.of(), null, EmbeddingState.BUILDING);
        EmbedWorkTest.assertRefused("ofRows", () -> Embedder.of(e, two, EmbedderTest::model));
        EmbedWorkTest.assertRefused("not text", () -> Embedder.of(e, number, EmbedderTest::model));
        assertThrows(IllegalArgumentException.class, () -> Embedder.of(e, SPACE, EmbedderTest::model).batch(0));

        assertTrue(e.ddl(Ddl.createEmbedding(two.embedding())).committed());
        Id[] id = new Id[1];
        assertTrue(EntityTest.commit(e, t -> id[0] = t.insert("pair", Row.of(null, 7))).committed());
        try (Embedder m = Embedder.ofRows(e, two, rows -> rows.stream().map(r -> Vec.float32(r.get(0) == null ? 1 : 2,
                (int) r.get(1))).toList())) {
            step(m, () -> m.landed() == 1);
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Vec.float32(1, 7), t.vector("pair", id[0], "p@v1").orElseThrow().vec());
            t.commit(CommitOptions.none());
        }
        // A version retired under it: told to whoever steps it.
        try (Embedder m = Embedder.ofRows(e, two, rows -> List.of())) {
            assertTrue(e.ddl(Ddl.setEmbeddingState("p@v1", EmbeddingState.ACTIVE)).committed());
            assertTrue(e.ddl(Ddl.setEmbeddingState("p@v1", EmbeddingState.RETIRED)).committed());
            assertThrows(EngineException.class, m::step);
        }
    }
}
