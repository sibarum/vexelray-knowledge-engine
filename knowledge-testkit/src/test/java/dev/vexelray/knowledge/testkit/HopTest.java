package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.graph.GraphSchema;
import dev.vexelray.knowledge.testkit.graph.Knows;
import dev.vexelray.knowledge.testkit.graph.Knows_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §8.1, hops through the engine over the testkit's {@code org} graph (see {@link EdgeTest#world}): along
 * a co-located edge, an edge that is not, an edge to an edge and a reference, in each direction; with the edge bound;
 * left; a self-loop counted once going both ways; distinct far nodes; and the audit record's count of adjacency reads.
 */
final class HopTest {

    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    Engine open() throws IOException {
        driver = new LocalDriver();
        Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(GraphSchema.INSTANCE).committed());
        return e;
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    /** The query's rows, each its columns joined by a space, sorted. */
    static List<String> rows(Engine e, String rel) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return rows(t.query(IrText.parseRel(rel)));
        }
    }

    static List<String> rows(QueryResult q) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < q.rows().size(); i++) {
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < q.rows().get(i).size(); c++) {
                cells.add(String.valueOf(q.rows().get(i).get(c)));
            }
            out.add(String.join(" ", cells));
        }
        out.sort(null);
        return out;
    }

    /** {@code rel} projected to {@code outputs}, each {@code (name expr)}. */
    static String project(String rel, String outputs) {
        return "(project " + rel + " out " + outputs + ")";
    }

    @Test
    void hopsFollowEachKindOfLabelEachWay() throws IOException {
        Engine e = open();
        EdgeTest.world(e);
        String ada = "(filter (scan person p) (= p.name \"ada\"))";
        assertEquals(List.of("r1", "r2"), rows(e, project("(expand " + ada + " p org (authored) out - r inner)",
                "(t r.title)")), "co-located, out: a range under Ada");
        assertEquals(List.of("ada", "bob"), rows(e, project("(expand (filter (scan report r) (= r.title \"r2\")) r org "
                + "(authored) in - p inner)", "(n p.name)")), "co-located, in: the target's reverse index");
        assertEquals(List.of("bob"), rows(e, project("(expand " + ada + " p org (knows) out - q inner)", "(n q.name)")),
                "an edge, out");
        assertEquals(List.of("ada"), rows(e, project("(expand (filter (scan person p) (= p.name \"bob\")) p org (knows) "
                + "in - q inner)", "(n q.name)")), "an edge, in");
        assertEquals(List.of("r1"), rows(e, project("(expand (filter (scan report r) (= r.title \"r2\")) r org (cites) "
                + "out - c inner)", "(t c.title)")), "a reference, out: the column");
        assertEquals(List.of("r2"), rows(e, project("(expand (filter (scan report r) (= r.title \"r1\")) r org (cites) "
                + "in - c inner)", "(t c.title)")), "a reference, in: the referring rows");
        assertEquals(List.of("bob", "cy"), rows(e, project("(expand (scan authored a) a org (disputes) in - p inner)",
                "(n p.name)")), "an edge is a node: disputes lead in to authorships");
        assertEquals(List.of("wrong 2026"), rows(e, project("(expand (filter (scan person p) (= p.name \"bob\")) p org "
                + "(disputes) out d a inner)", "(w d.why) (y a.year)")), "and out from people, the edge bound");
        assertEquals(List.of("ada r1 2026", "ada r2 2026"), rows(e, project("(expand " + ada
                + " p org (authored) out a r inner)", "(n p.name) (t r.title) (y a.year)")), "the edge bound");
    }

    @Test
    void leftHopsBothWaysSelfLoopsAndDistinct() throws IOException {
        Engine e = open();
        EdgeTest.World w = EdgeTest.world(e);
        assertEquals(List.of("ada bob", "bob cy", "cy null"), rows(e, project(
                "(expand (scan person p) p org (knows) out - q left)", "(n p.name) (m q.name)")), "Cy knows no one");
        assertEquals(List.of("ada", "cy"), rows(e, project(
                "(expand (filter (scan person p) (= p.name \"bob\")) p org (knows) both - q inner)", "(n q.name)")),
                "both ways: out-edges, then in-edges");
        assertTrue(EntityTest.commit(e, t -> t.put(new Knows(t.newRef(Knows_.TYPE), w.cy(), w.cy(), 1))).committed());
        String cy = "(filter (scan person p) (= p.name \"cy\"))";
        assertEquals(List.of("bob", "cy"), rows(e, project("(expand " + cy + " p org (knows) both - q inner)",
                "(n q.name)")), "a self-loop counts once going both ways");
        assertEquals(List.of("cy"), rows(e, project("(expand " + cy + " p org (knows) out - q inner)", "(n q.name)")));
        assertEquals(List.of("bob", "cy"), rows(e, project("(expand " + cy + " p org (knows) in - q inner)",
                "(n q.name)")));
        // Each report once, however many authors lead to it.
        String all = "(expand (scan person p) p org (authored) out - r inner)";
        assertEquals(List.of("r1", "r2", "r2"), rows(e, project(all, "(t r.title)")));
        assertEquals(List.of("r1", "r2"), rows(e, project("(distinct " + all + " r.id)", "(t r.title)")));
    }

    @Test
    void everyAdjacencyPathGivesTheSameRowsAndIsCounted() throws IOException {
        Engine e = open();
        EdgeTest.world(e);
        String rel = project("(expand (scan person p) p org (authored) out a r inner)", "(n p.name) (t r.title)");
        List<String> want = List.of("ada r1", "ada r2", "bob r2");
        for (int k = 0; k < 2; k++) {
            int choice = k;
            try (Txn t = Hosts.inProcess(e).begin(TxnOptions.snapshot(), cs -> choice)) {
                QueryResult q = t.query(IrText.parseRel(rel));
                assertEquals(want, rows(q), "path " + k);
                assertEquals(3, q.audit().adjacencyReads(), "one read per person");
                String plan = t.explain(IrText.parseRel(rel)).toString();
                assertTrue(plan.contains(k == 0 ? "authored out by subtree of authored"
                        : "authored out by index authored__author"), plan);
                assertEquals(k == 0 ? List.of() : List.of("authored__author"), q.audit().indexes());
            }
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            QueryResult q = t.query(IrText.parseRel("(expand (scan person p) p org (knows) both - q inner)"));
            assertEquals(6, q.audit().adjacencyReads(), "two legs for each of three people");
        }
    }
}
