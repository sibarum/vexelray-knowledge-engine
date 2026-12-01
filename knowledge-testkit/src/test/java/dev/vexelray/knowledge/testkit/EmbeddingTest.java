package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.api.entity.SpaceType;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.DocV2_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.testkit.kb.Meta_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.2 and §8.1, embedding spaces: declared spaces are registered with their package's types, each with a
 * vector table per entity type, and kept across a restart; a registration may change a space's indexes and threshold,
 * keeping its state, and nothing else; spaces created and dropped by DDL are checked against the tables; a table a
 * space applies to cannot be dropped; a space's vector tables are the engine's alone.
 */
final class EmbeddingTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(KbSchema.INSTANCE).committed());
        return e;
    }

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    /** A schema of spaces alone, over tables already registered. */
    static Schema spaces(EmbeddingDef... spaces) {
        return new Schema() {
            @Override
            public List<EntityType<?>> types() {
                return List.of();
            }

            @Override
            public List<SpaceType> embeddings() {
                List<SpaceType> out = new ArrayList<>();
                for (EmbeddingDef s : spaces) {
                    out.add(() -> s);
                }
                return out;
            }
        };
    }

    static final EmbeddingDef V1 = DocV1_.TYPE.embedding();
    static final EmbeddingDef V2 = DocV2_.TYPE.embedding();

    static String refused(ShardEngine e, Schema s) {
        return assertThrows(EngineException.class, () -> e.register(s)).getMessage();
    }

    static String refused(ShardEngine e, Ddl ddl) {
        return assertThrows(EngineException.class, () -> e.ddl(ddl)).getMessage();
    }

    @Test
    void declaredSpacesAreRegisteredWithTheirTablesAndKept() throws IOException {
        assertEquals(new EmbeddingDef("doc@v1", List.of("chunk"), List.of("text"), ElementType.FLOAT32, 4, true,
                List.of(EmbeddingDef.Hnsw.of(ScoreMode.COSINE)), 0.82, EmbeddingState.ACTIVE), V1);
        assertEquals(List.of(new EmbeddingDef.Hnsw(ScoreMode.COSINE, 8, 64), EmbeddingDef.Hnsw.of(ScoreMode.DOT)),
                V2.indexes());
        assertEquals(EmbeddingState.BUILDING, V2.state());
        assertEquals("doc", V2.base());
        assertEquals("doc@v1", DocV1_.SPACE.key());
        assertEquals(Chunk_.TYPE, DocV1_.SPACE.entity());
        assertEquals(List.of("doc", "cites"), Meta_.SPACE_CITES.space().embedding().tables());
        ShardEngine e = open();
        assertEquals(Optional.of(V1), e.embedding("doc@v1"));
        assertEquals(Optional.of(V2), e.embedding("doc@v2"));
        for (String table : List.of("$vec:doc@v1:chunk", "$vec:doc@v2:chunk", "$vec:meta@v1:doc",
                "$vec:meta@v1:cites")) {
            TableDef t = e.table(table).orElseThrow(() -> new AssertionError("no table " + table));
            assertTrue(t.isSystem(), table);
            assertEquals(table.substring(table.lastIndexOf(':') + 1), t.extensionOf(), table);
        }
        e.close();
        open.clear();
        ShardEngine again = open();                          // kept, and registering again changes nothing
        assertEquals(Optional.of(V1), again.embedding("doc@v1"));
        assertEquals(Optional.of(Meta_.TYPE.embedding()), again.embedding("meta@v1"));
        assertEquals(Optional.empty(), again.embedding("doc@v3"));
    }

    @Test
    void aRegistrationChangesOnlyIndexesAndTheThreshold() throws IOException {
        ShardEngine e = open();
        // Indexes and the threshold change, and the stored state is kept: v2 stays building whatever is declared.
        EmbeddingDef fewer = new EmbeddingDef("doc@v1", V1.tables(), V1.sources(), V1.type(), V1.dims(), true,
                List.of(EmbeddingDef.Hnsw.of(ScoreMode.L2)), null, EmbeddingState.ACTIVE);
        EmbeddingDef v2Active = V2.withState(EmbeddingState.ACTIVE);
        assertTrue(e.register(spaces(fewer, v2Active)).committed());
        assertEquals(Optional.of(fewer), e.embedding("doc@v1"));
        assertEquals(Optional.of(V2), e.embedding("doc@v2"), "registration does not change a state");
        // Anything else is a new version.
        record Case(EmbeddingDef space, String problem) {
        }
        for (Case c : List.of(
                new Case(new EmbeddingDef("doc@v1", V1.tables(), V1.sources(), V1.type(), 8, true, List.of(), null,
                        EmbeddingState.ACTIVE), "FLOAT32[4] → FLOAT32[8]"),
                new Case(new EmbeddingDef("doc@v1", V1.tables(), V1.sources(), ElementType.FLOAT16, 4, true, List.of(),
                        null, EmbeddingState.ACTIVE), "FLOAT32[4] → FLOAT16[4]"),
                new Case(new EmbeddingDef("doc@v1", V1.tables(), List.of("text", "seq"), V1.type(), 4, true, List.of(),
                        null, EmbeddingState.ACTIVE), "sources [text] → [text, seq]"),
                new Case(new EmbeddingDef("doc@v1", List.of("chunk", "doc"), List.of(), V1.type(), 4, true, List.of(),
                        null, EmbeddingState.ACTIVE), "tables [chunk] → [chunk, doc]"),
                new Case(new EmbeddingDef("doc@v1", V1.tables(), V1.sources(), V1.type(), 4, false, List.of(), null,
                        EmbeddingState.ACTIVE), "synchronous true → false"))) {
            String v = refused(e, spaces(c.space()));
            assertTrue(v.contains(c.problem()) && v.contains("new version, with a new key"), v);
        }
        assertTrue(refused(e, spaces(V1, V1)).contains("two embedding spaces have key doc@v1"));
        assertEquals(Optional.of(fewer), e.embedding("doc@v1"), "a refused registration changes nothing");
        // A new version over the same type registers with its own table.
        EmbeddingDef v3 = new EmbeddingDef("doc@v3", List.of("chunk"), List.of(), ElementType.INT8, 16, false,
                List.of(), null, EmbeddingState.BUILDING);
        assertTrue(e.register(spaces(v3)).committed());
        assertTrue(e.table("$vec:doc@v3:chunk").isPresent());
    }

    @Test
    void spacesAreCheckedAgainstTheTables() throws IOException {
        ShardEngine e = open();
        assertTrue(e.ddl(Ddl.createTable(TableDef.builder("flag").column("x", ColumnType.INT4).extensionOf("doc")
                .build())).committed());
        record Case(EmbeddingDef space, String problem) {
        }
        for (Case c : List.of(
                new Case(space("x@v1", List.of("nosuch"), List.of()), "table nosuch does not exist"),
                new Case(space("x@v1", List.of("flag"), List.of()), "table flag is an extension"),
                new Case(space("x@v1", List.of("doc", "chunk"), List.of("title")), "source title is not a column of chunk"),
                new Case(V1, "embedding doc@v1 exists"))) {
            String v = refused(e, Ddl.createEmbedding(c.space()));
            assertTrue(v.contains(c.problem()), v + " / " + c.problem());
        }
        assertEquals(Optional.empty(), e.embedding("x@v1"));
        EmbeddingDef x = space("x@v1", List.of("doc", "chunk"), List.of());
        assertTrue(e.ddl(Ddl.createEmbedding(x)).committed());
        assertEquals(Optional.of(x), e.embedding("x@v1"));
        assertTrue(e.table("$vec:x@v1:doc").isPresent() && e.table("$vec:x@v1:chunk").isPresent());
        assertTrue(e.ddl(Ddl.dropEmbedding("x@v1")).committed());
        assertEquals(Optional.empty(), e.embedding("x@v1"));
        assertFalse(e.table("$vec:x@v1:doc").isPresent() || e.table("$vec:x@v1:chunk").isPresent());
        assertTrue(refused(e, Ddl.dropEmbedding("x@v1")).contains("no embedding x@v1"));
    }

    static EmbeddingDef space(String key, List<String> tables, List<String> sources) {
        return new EmbeddingDef(key, tables, sources, ElementType.FLOAT32, 2, false, List.of(), null,
                EmbeddingState.BUILDING);
    }

    @Test
    void aTableASpaceAppliesToCannotBeDroppedAndItsVectorTablesAreTheEngines() throws IOException {
        ShardEngine e = open();
        assertTrue(e.ddl(Ddl.createTable(TableDef.builder("solo").column("x", ColumnType.TEXT).build())).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(space("solo@v1", List.of("solo"), List.of("x")))).committed());
        String v = refused(e, Ddl.dropTable("solo"));
        assertTrue(v.contains("has embedding space solo@v1"), v);
        // The vector table: no user may create, drop or change one.
        String vec = "$vec:solo@v1:solo";
        for (Ddl ddl : List.of(Ddl.dropTable(vec), Ddl.addColumn(vec, "y", ColumnType.INT4),
                Ddl.addIndex(vec, new IndexDef("by_coef", List.of("coef"), false)),
                Ddl.createTable(TableDef.builder("$vec:mine@v1:solo").column("x", ColumnType.INT4).build()))) {
            v = refused(e, ddl);
            assertTrue(v.contains("engine's"), v);
        }
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("$Vec").column("x", ColumnType.INT4).build(), "a system name's rule");
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("x").column("y", ColumnType.ID)
                .references("$vec:solo@v1:solo", dev.vexelray.knowledge.api.DeleteRule.CASCADE).build(),
                "only a table's own name may be a system name");
        assertTrue(e.ddl(Ddl.dropEmbedding("solo@v1")).committed());
        Outcome dropped = e.ddl(Ddl.dropTable("solo"));
        assertTrue(dropped.committed(), dropped.toString());
    }

    @Test
    void aSpaceAndADropOfItsTableDoNotBothCommit() throws Exception {
        ShardEngine e = open();
        int both = 0;
        for (int i = 0; i < 60; i++) {
            String table = "t" + i;
            assertTrue(e.ddl(Ddl.createTable(TableDef.builder(table).column("x", ColumnType.INT4).build()))
                    .committed());
            EmbeddingDef s = space("s" + i + "@v1", List.of(table), List.of());
            var create = java.util.concurrent.CompletableFuture.supplyAsync(() ->
                    GraphTest.attempt(e, Ddl.createEmbedding(s)));
            var drop = java.util.concurrent.CompletableFuture.supplyAsync(() -> GraphTest.attempt(e, Ddl.dropTable(table)));
            boolean created = create.get();
            boolean droppedIt = drop.get();
            both += created && droppedIt ? 1 : 0;
            assertTrue(e.embedding(s.key()).isEmpty() || e.table(table).isPresent(),
                    "space " + s.key() + " applies to a table that was dropped");
        }
        assertEquals(0, both, "both committed");
    }

    @Test
    void definitionsAreChecked() {
        for (String key : List.of("doc", "doc@", "@v1", "doc@v1@v2", "Doc@V1", "doc@v-1", "1doc@v1")) {
            assertThrows(IllegalArgumentException.class, () -> space(key, List.of("t"), List.of()), key);
        }
        space("doc@2024_06", List.of("t"), List.of());           // a version may start with a digit
        assertThrows(IllegalArgumentException.class, () -> space("d@v1", List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> space("d@v1", List.of("t", "t"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> space("d@v1", List.of("t"), List.of("x", "x")));
        assertThrows(IllegalArgumentException.class, () -> new EmbeddingDef("d@v1", List.of("t"), List.of(),
                ElementType.FLOAT32, 4097, false, List.of(), null, EmbeddingState.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new EmbeddingDef("d@v1", List.of("t"), List.of(),
                ElementType.FLOAT32, 4, false, List.of(EmbeddingDef.Hnsw.of(ScoreMode.DOT),
                new EmbeddingDef.Hnsw(ScoreMode.DOT, 4, 10)), null, EmbeddingState.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new EmbeddingDef.Hnsw(ScoreMode.L2, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new EmbeddingDef.Hnsw(ScoreMode.L2, 16, 8));
        assertThrows(IllegalArgumentException.class, () -> new EmbeddingDef("d@v1", List.of("t"), List.of(),
                ElementType.FLOAT32, 4, false, List.of(), Double.NaN, EmbeddingState.ACTIVE));
    }
}
