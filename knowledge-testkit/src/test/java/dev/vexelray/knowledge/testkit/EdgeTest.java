package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EdgeDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.graph.Authored;
import dev.vexelray.knowledge.testkit.graph.Authored_;
import dev.vexelray.knowledge.testkit.graph.Disputes;
import dev.vexelray.knowledge.testkit.graph.Disputes_;
import dev.vexelray.knowledge.testkit.graph.GraphSchema;
import dev.vexelray.knowledge.testkit.graph.Knows;
import dev.vexelray.knowledge.testkit.graph.Knows_;
import dev.vexelray.knowledge.testkit.graph.Person;
import dev.vexelray.knowledge.testkit.graph.Person_;
import dev.vexelray.knowledge.testkit.graph.Report;
import dev.vexelray.knowledge.testkit.graph.Report_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §8.1, edges: edge entities are tables naming a source and a target, kept in the catalog; a co-located
 * edge's out-edges are a range under its source; deleting a node follows each edge end's rule, co-located or not, and
 * an edge whose target is an edge goes with it.
 */
final class EdgeTest {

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

    static Outcome commit(ShardEngine e, Consumer<Txn> body) {
        return EntityTest.commit(e, body);
    }

    static <T> Optional<T> read(ShardEngine e, Ref<T> ref) {
        return EntityTest.read(e, ref);
    }

    /**
     * Ada and Bob; Ada authored r1 and r2, Bob r2; Ada knows Bob, Bob knows Cy; Bob disputes Ada's r1, and Cy Bob's
     * r2.
     */
    record World(Ref<Person> ada, Ref<Person> bob, Ref<Person> cy, Ref<Report> r1, Ref<Report> r2,
                 List<Ref<Authored>> authored, List<Ref<Knows>> knows, List<Ref<Disputes>> disputes) {
    }

    static World world(ShardEngine e) {
        List<Object> out = new ArrayList<>();
        assertTrue(commit(e, t -> {
            Ref<Person> ada = t.newRef(Person_.TYPE);
            Ref<Person> bob = t.newRef(Person_.TYPE);
            Ref<Person> cy = t.newRef(Person_.TYPE);
            t.put(new Person(ada, "ada"));
            t.put(new Person(bob, "bob"));
            t.put(new Person(cy, "cy"));
            Ref<Report> r1 = t.newRef(Report_.TYPE);
            Ref<Report> r2 = t.newRef(Report_.TYPE);
            t.put(new Report(r1, "r1", null));
            t.put(new Report(r2, "r2", r1));
            List<Ref<Authored>> authored = new ArrayList<>();
            for (Object[] a : new Object[][] {{ada, r1}, {ada, r2}, {bob, r2}}) {
                Ref<Authored> ref = t.newRef(Authored_.TYPE);
                @SuppressWarnings("unchecked") Authored edge = new Authored(ref, (Ref<Person>) a[0],
                        (Ref<Report>) a[1], 2026);
                t.put(edge);
                authored.add(ref);
            }
            List<Ref<Knows>> knows = new ArrayList<>();
            for (List<Ref<Person>> k : List.of(List.of(ada, bob), List.of(bob, cy))) {
                Ref<Knows> ref = t.newRef(Knows_.TYPE);
                t.put(new Knows(ref, k.get(0), k.get(1), 2020));
                knows.add(ref);
            }
            List<Ref<Disputes>> disputes = new ArrayList<>();
            Ref<Disputes> d1 = t.newRef(Disputes_.TYPE);
            t.put(new Disputes(d1, bob, authored.get(0), "wrong"));
            Ref<Disputes> d2 = t.newRef(Disputes_.TYPE);
            t.put(new Disputes(d2, cy, authored.get(2), null));
            disputes.add(d1);
            disputes.add(d2);
            out.addAll(List.of(ada, bob, cy, r1, r2, authored, knows, disputes));
        }).committed());
        @SuppressWarnings("unchecked") World w = new World((Ref<Person>) out.get(0), (Ref<Person>) out.get(1),
                (Ref<Person>) out.get(2), (Ref<Report>) out.get(3), (Ref<Report>) out.get(4),
                (List<Ref<Authored>>) out.get(5), (List<Ref<Knows>>) out.get(6), (List<Ref<Disputes>>) out.get(7));
        return w;
    }

    static Set<Id> ids(ShardEngine e, String table) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return IntegrityTest.ids(t, table);
        }
    }

    static Set<Id> idsOf(List<? extends Ref<?>> refs) {
        Set<Id> out = new HashSet<>();
        refs.forEach(r -> out.add(r.id()));
        return out;
    }

    @Test
    void edgeTypesNameTheirEndsInTheCatalog() throws IOException {
        ShardEngine e = open();
        for (int pass = 0; pass < 2; pass++) {
            TableDef authored = e.table("authored").orElseThrow();
            assertEquals(new EdgeDef("author", "report"), authored.edge());
            assertTrue(authored.isEdge() && authored.coLocated());
            TableDef knows = e.table("knows").orElseThrow();
            assertEquals(new EdgeDef("from", "to"), knows.edge());
            assertTrue(knows.isEdge() && !knows.coLocated());
            assertEquals("authored", e.table("disputes").orElseThrow().references().get(1).target());
            assertFalse(e.table("person").orElseThrow().isEdge());
            e.close();
            open.clear();
            e = open();                                     // the catalog gives them back after a restart
        }
    }

    @Test
    void aCoLocatedEdgesOutEdgesAreARangeUnderItsSource() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanUnder("authored", w.ada().id())) {
            Set<Id> under = new HashSet<>();
            while (c.next()) {
                under.add(c.id());
            }
            assertEquals(idsOf(w.authored().subList(0, 2)), under);
        }
        assertEquals(w.ada(), read(e, w.authored().getFirst()).orElseThrow().author(), "found by ID, under Ada");
    }

    @Test
    void deletingANodeFollowsEachEdgeEndsRule() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        // Cy is the target of a knows edge, RESTRICT.
        String v = EntityTest.violated(commit(e, t -> t.delete(w.cy())));
        assertTrue(v.contains("knows.to"), v);
        // A report goes with the authored edges into it, found by the target's reverse index, and the dispute of one.
        assertTrue(commit(e, t -> t.delete(w.r2())).committed());
        assertEquals(idsOf(w.authored().subList(0, 1)), ids(e, "authored"));
        assertEquals(idsOf(w.disputes().subList(0, 1)), ids(e, "disputes"), "an edge to an edge goes with it");
        // Ada goes with her co-located authored edges (a subtree), the dispute of hers and the knows edge from her.
        assertTrue(commit(e, t -> t.delete(w.ada())).committed());
        assertEquals(Set.of(), ids(e, "authored"));
        assertEquals(Set.of(), ids(e, "disputes"));
        assertEquals(idsOf(w.knows().subList(1, 2)), ids(e, "knows"));
        assertTrue(read(e, w.r1()).isPresent(), "a CASCADE end deletes edges, not the other end");
        // Bob goes with his knows edge to Cy, which then may go too.
        assertTrue(commit(e, t -> {
            t.delete(w.bob());
            t.delete(w.cy());
        }).committed());
        assertEquals(Set.of(), ids(e, "knows"));
        assertEquals(Set.of(w.r1().id()), ids(e, "report"));
    }

    @Test
    void anEdgeNeedsBothEnds() throws IOException {
        ShardEngine e = open();
        World w = world(e);
        String v = EntityTest.violated(commit(e, t -> t.put(new Knows(t.newRef(Knows_.TYPE), w.ada(),
                t.newRef(Person_.TYPE), 1))));
        assertTrue(v.contains("does not exist"), v);
        assertTrue(commit(e, t -> t.put(new Knows(t.newRef(Knows_.TYPE), w.cy(), w.cy(), 1))).committed(),
                "a self-loop is an edge like any other");
    }

    @Test
    void untypedEdgeTablesAreCheckedAndKept() throws IOException {
        ShardEngine e = open();
        TableDef link = TableDef.builder("link")
                .column("a", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).source()
                .column("b", ColumnType.ID).notNull().references("report", DeleteRule.RESTRICT).target()
                .column("w", ColumnType.FLOAT8).build();
        assertTrue(e.ddl(Ddl.createTable(link)).committed());
        assertEquals(new EdgeDef("a", "b"), e.table("link").orElseThrow().edge());
        String v = assertThrows(EngineException.class, () -> e.ddl(Ddl.createTable(TableDef.builder("bad")
                .column("a", ColumnType.ID).notNull().references("nowhere", DeleteRule.CASCADE).source()
                .column("b", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).target()
                .build()))).getMessage();
        assertTrue(v.contains("nowhere"), v);
        // Its ends are references like any other: the source's rule deletes the edge, the target's restricts.
        World w = world(e);
        assertTrue(commit(e, t -> t.insert("link", Row.of(w.bob().id(), w.r1().id(), 0.5))).committed());
        assertTrue(EntityTest.violated(commit(e, t -> t.delete(w.r1()))).contains("link.b"));
        assertTrue(commit(e, t -> {
            t.delete(w.knows().getFirst());
            t.delete(w.bob());
        }).committed());
        assertEquals(Set.of(), ids(e, "link"));
    }
}
