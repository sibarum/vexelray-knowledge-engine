package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.GraphDef.Label;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.GraphType;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.graph.GraphSchema;
import dev.vexelray.knowledge.testkit.graph.Org_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §8.1, graphs: a declared graph is registered with its package's types and kept in the catalog;
 * registering a changed graph registers it, change by change; graphs created and dropped by DDL are checked against the
 * tables; a table a graph names cannot be dropped.
 */
final class GraphTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(GraphSchema.INSTANCE).committed());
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

    /** A schema of graphs alone, over tables already registered. */
    static Schema graphs(GraphDef... graphs) {
        return new Schema() {
            @Override
            public List<EntityType<?>> types() {
                return List.of();
            }

            @Override
            public List<GraphType> graphs() {
                List<GraphType> out = new ArrayList<>();
                for (GraphDef g : graphs) {
                    out.add(() -> g);
                }
                return out;
            }
        };
    }

    static final GraphDef ORG = Org_.TYPE.graph();

    static String refused(ShardEngine e, Schema s) {
        return assertThrows(EngineException.class, () -> e.register(s)).getMessage();
    }

    static String refused(ShardEngine e, Ddl ddl) {
        return assertThrows(EngineException.class, () -> e.ddl(ddl)).getMessage();
    }

    @Test
    void aDeclaredGraphIsRegisteredAndKept() throws IOException {
        ShardEngine e = open();
        assertEquals(new GraphDef("org", List.of("person", "report", "authored"), List.of(
                Label.edge("authored"), Label.edge("knows"), Label.edge("disputes"),
                Label.reference("report", "cites").as("cites"))), ORG);
        assertEquals(Optional.of(ORG), e.graph("org"));
        assertEquals("org.authored", Org_.authored.toString());
        assertEquals(Label.reference("report", "cites").as("cites"), Org_.cites.def());
        e.close();
        open.clear();
        ShardEngine again = open();                          // registering it again changes nothing
        assertEquals(Optional.of(ORG), again.graph("org"));
        assertEquals(Optional.empty(), again.graph("nosuch"));
    }

    @Test
    void anyChangeToAGraphRegisters() throws IOException {
        ShardEngine e = open();
        List<GraphDef> changes = List.of(
                // An alias renamed.
                new GraphDef("org", ORG.nodes(), List.of(Label.edge("authored"), Label.edge("knows"),
                        Label.edge("disputes"), Label.reference("report", "cites").as("cited"))),
                // A label removed.
                new GraphDef("org", ORG.nodes(), List.of(Label.edge("authored").as("wrote"), Label.edge("disputes"))),
                // A node removed with the labels that needed it.
                new GraphDef("org", List.of("person"), List.of(Label.edge("knows"))),
                // A node and a label added back.
                new GraphDef("org", List.of("person", "report"), List.of(Label.edge("knows"),
                        Label.reference("report", "cites"))));
        for (GraphDef changed : changes) {
            assertTrue(e.register(graphs(changed)).committed(), changed.toString());
            assertEquals(Optional.of(changed), e.graph("org"));
        }
        // A second graph over the same tables, registered with the first.
        GraphDef people = new GraphDef("people", List.of("person"), List.of(Label.edge("knows")));
        assertTrue(e.register(graphs(ORG, people)).committed());
        assertEquals(Optional.of(ORG), e.graph("org"));
        assertEquals(Optional.of(people), e.graph("people"));
        assertTrue(refused(e, graphs(people, people)).contains("two graphs are named people"));
        String v = refused(e, graphs(new GraphDef("org", List.of("person"), List.of(Label.edge("authored")))));
        assertTrue(v.contains("label authored: report is not a node of the graph"), v);
        assertEquals(Optional.of(ORG), e.graph("org"), "a refused registration changes nothing");
    }

    @Test
    void graphsAreCheckedAgainstTheTables() throws IOException {
        ShardEngine e = open();
        assertTrue(e.ddl(Ddl.createTable(TableDef.builder("note").column("text", ColumnType.TEXT)
                .extensionOf("report").build())).committed());
        record Case(GraphDef graph, String problem) {
        }
        for (Case c : List.of(
                new Case(new GraphDef("g", List.of("nosuch"), List.of()), "node nosuch does not exist"),
                new Case(new GraphDef("g", List.of("note"), List.of()), "node note is an extension"),
                new Case(new GraphDef("g", List.of("person"), List.of(Label.edge("gone"))),
                        "label gone: table gone does not exist"),
                new Case(new GraphDef("g", List.of("person"), List.of(Label.edge("person"))),
                        "person is not an edge table"),
                new Case(new GraphDef("g", List.of("report"), List.of(Label.reference("report", "title"))),
                        "report.title is not a reference"),
                new Case(new GraphDef("g", List.of("person", "report"), List.of(Label.edge("disputes"))),
                        "label disputes: authored is not a node of the graph"),
                new Case(new GraphDef("g", List.of("person"), List.of(Label.reference("report", "cites"))),
                        "report is not a node of the graph"),
                new Case(ORG, "graph org exists"))) {
            String v = refused(e, Ddl.createGraph(c.graph()));
            assertTrue(v.contains(c.problem()), v + " / " + c.problem());
        }
        assertEquals(Optional.empty(), e.graph("g"));
        GraphDef cites = new GraphDef("citations", List.of("report"), List.of(Label.reference("report", "cites")));
        assertTrue(e.ddl(Ddl.createGraph(cites)).committed());
        assertEquals(Optional.of(cites), e.graph("citations"));
        assertTrue(e.ddl(Ddl.dropGraph("citations")).committed());
        assertEquals(Optional.empty(), e.graph("citations"));
        assertTrue(refused(e, Ddl.dropGraph("citations")).contains("no graph citations"));
    }

    @Test
    void aTableAGraphNamesCannotBeDropped() throws IOException {
        ShardEngine e = open();
        // knows is referred to by nothing: only the graph keeps it.
        String v = refused(e, Ddl.dropTable("knows"));
        assertTrue(v.contains("named by graph org"), v);
        GraphDef second = new GraphDef("people", List.of("person"), List.of(Label.edge("knows")));
        assertTrue(e.ddl(Ddl.createGraph(second)).committed());
        v = refused(e, Ddl.dropTable("knows"));
        assertTrue(v.contains("named by graph org, people"), v);
        assertTrue(e.ddl(Ddl.dropGraph("people")).committed());
        assertTrue(e.register(graphs(new GraphDef("org", ORG.nodes(), List.of(Label.edge("authored"),
                Label.edge("disputes"))))).committed());
        Outcome dropped = e.ddl(Ddl.dropTable("knows"));
        assertTrue(dropped.committed(), dropped.toString());
        assertEquals(Optional.empty(), e.table("knows"));
    }

    @Test
    void aGraphAndADropOfItsTableDoNotBothCommit() throws Exception {
        ShardEngine e = open();
        int both = 0;
        for (int i = 0; i < 60; i++) {
            String table = "t" + i;
            assertTrue(e.ddl(Ddl.createTable(TableDef.builder(table).column("x", ColumnType.INT4).build()))
                    .committed());
            GraphDef g = new GraphDef("g" + i, List.of(table), List.of());
            var create = java.util.concurrent.CompletableFuture.supplyAsync(() -> attempt(e, Ddl.createGraph(g)));
            var drop = java.util.concurrent.CompletableFuture.supplyAsync(() -> attempt(e, Ddl.dropTable(table)));
            boolean created = create.get();
            boolean droppedIt = drop.get();
            both += created && droppedIt ? 1 : 0;
            assertTrue(e.graph(g.name()).isEmpty() || e.table(table).isPresent(),
                    "graph " + g.name() + " names a table that was dropped");
        }
        assertEquals(0, both, "both committed");
    }

    /** Whether a schema change committed; refused or in conflict, it did not. */
    static boolean attempt(ShardEngine e, Ddl ddl) {
        try {
            return e.ddl(ddl).committed();
        } catch (EngineException refused) {
            return false;
        }
    }
}
