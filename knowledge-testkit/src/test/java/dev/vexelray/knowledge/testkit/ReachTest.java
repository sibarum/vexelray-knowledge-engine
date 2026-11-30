package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §8.2, reach is bounded by the graph, not by its paths: on a ladder of diamonds (2^n paths from bottom
 * to top) and a clique, a reach reads each node's adjacency once per start, counted through the audit record; it gives
 * each node once at its shortest depth; and past {@code query.maxRows} visited nodes it fails with
 * {@link QueryTooLarge}. Also depth ranges, cycles, several starts, both directions, and a reach over a co-located edge
 * and a reference.
 */
final class ReachTest {

    static final TableDef V = TableDef.builder("v").column("name", ColumnType.TEXT).notNull()
            .column("up", ColumnType.ID).references("v", DeleteRule.SET_NULL).build();
    static final TableDef E = TableDef.builder("e")
            .column("a", ColumnType.ID).notNull().references("v", DeleteRule.CASCADE).source()
            .column("b", ColumnType.ID).notNull().references("v", DeleteRule.CASCADE).target().build();
    static final TableDef C = TableDef.builder("c")
            .column("a", ColumnType.ID).notNull().references("v", DeleteRule.CASCADE).parent().source()
            .column("b", ColumnType.ID).notNull().references("v", DeleteRule.CASCADE).target().build();
    static final GraphDef G = new GraphDef("lad", List.of("v"), List.of(GraphDef.Label.edge("e"),
            GraphDef.Label.edge("c"), GraphDef.Label.reference("v", "up").as("up")));

    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open(ShardSettings settings) {
        driver = new LocalDriver();
        try {
            ShardEngine e = ShardEngine.open(new FaultyFileIO(), settings, driver);
            open.add(e);
            for (TableDef d : List.of(V, E, C)) {
                e.ddl(Ddl.createTable(d));
            }
            assertTrue(e.ddl(Ddl.createGraph(G)).committed());
            return e;
        } catch (IOException x) {
            throw new AssertionError(x);
        }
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

    /** Nodes named as given, and edges of {@code table} between them by name, in one commit. */
    static Map<String, Id> build(ShardEngine e, String table, List<String> names, List<String[]> edges) {
        Map<String, Id> ids = new TreeMap<>();
        assertTrue(EntityTest.commit(e, t -> {
            for (String n : names) {
                ids.put(n, t.insert("v", Row.of(n, null)));
            }
            for (String[] edge : edges) {
                t.insert(table, Row.of(ids.get(edge[0]), ids.get(edge[1])));
            }
        }).committed());
        return ids;
    }

    /** A ladder of {@code n} diamonds: t0 to a0 and b0, both to t1, and so on to tn; 2^n paths from t0 to tn. */
    static Map<String, Id> ladder(ShardEngine e, String table, int n) {
        List<String> names = new ArrayList<>();
        List<String[]> edges = new ArrayList<>();
        for (int i = 0; i <= n; i++) {
            names.add("t" + i);
            if (i < n) {
                names.add("a" + i);
                names.add("b" + i);
                edges.add(new String[] {"t" + i, "a" + i});
                edges.add(new String[] {"t" + i, "b" + i});
                edges.add(new String[] {"a" + i, "t" + (i + 1)});
                edges.add(new String[] {"b" + i, "t" + (i + 1)});
            }
        }
        return build(e, table, names, edges);
    }

    /** Each reached node's name with its depth, sorted. */
    static List<String> reached(QueryResult q) {
        List<String> out = new ArrayList<>();
        int name = q.columns().indexOf("q.name");
        int depth = q.columns().indexOf("d.depth");
        for (Row r : q.rows()) {
            out.add(r.get(name) + "@" + r.get(depth));
        }
        out.sort(null);
        return out;
    }

    static QueryResult query(ShardEngine e, String rel) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.query(IrText.parseRel(rel));
        }
    }

    static String from(String name) {
        return "(filter (scan v p) (= p.name \"" + name + "\"))";
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)  // a runaway reach fails, not hangs
    void aLadderOfDiamondsIsReadOnceANodeNotOnceAPath() {
        for (String table : List.of("e", "c")) {                // not co-located, and co-located
            ShardEngine e = open(EngineTest.SETTINGS);
            int n = 20;                                         // 2^20 paths from bottom to top
            ladder(e, table, n);
            QueryResult up = query(e, "(reach " + from("t0") + " p lad (" + table + ") out 1 64 q d)");
            List<String> want = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                want.add("a" + i + "@" + (2 * i + 1));
                want.add("b" + i + "@" + (2 * i + 1));
                want.add("t" + (i + 1) + "@" + (2 * i + 2));
            }
            want.sort(null);
            assertEquals(want, reached(up), "each node once, at its shortest depth");
            assertEquals(3 * n + 1, up.audit().adjacencyReads(), "each node expanded once");
            QueryResult both = query(e, "(reach " + from("t" + n / 2) + " p lad (" + table + ") both 0 64 q d)");
            assertEquals(3 * n + 1, both.rows().size(), "the whole ladder, the start at depth 0");
            assertEquals(2 * (3 * n + 1), both.audit().adjacencyReads(), "two legs per node");
            // Depths bound what is emitted and what is read: nodes at depth max are reached, not expanded.
            QueryResult band = query(e, "(reach " + from("t0") + " p lad (" + table + ") out 2 4 q d)");
            assertEquals(List.of("a1@3", "b1@3", "t1@2", "t2@4"), reached(band));
            assertEquals(1 + 2 + 1 + 2, band.audit().adjacencyReads(), "depths 0 to 3 expanded");
            assertEquals(List.of("t0@0"), reached(query(e, "(reach " + from("t0") + " p lad (" + table
                    + ") in 0 64 q d)")), "nothing leads into the bottom: only the start");
        }
    }

    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aCliqueIsReadOnceANode() {
        ShardEngine e = open(EngineTest.SETTINGS);
        int k = 25;
        List<String> names = new ArrayList<>();
        List<String[]> edges = new ArrayList<>();
        for (int i = 0; i < k; i++) {
            names.add("n" + i);
            for (int j = 0; j < k; j++) {
                edges.add(new String[] {"n" + i, "n" + j});    // self-loops too
            }
        }
        build(e, "e", names, edges);
        QueryResult all = query(e, "(reach " + from("n0") + " p lad (e) both 1 64 q d)");
        assertEquals(k - 1, all.rows().size());
        assertTrue(reached(all).stream().allMatch(s -> s.endsWith("@1")), "everyone at depth 1");
        assertEquals(2L * k, all.audit().adjacencyReads(), "the start and depth 1 expanded, once each");
        assertEquals(2, query(e, "(reach " + from("n0") + " p lad (e) both 1 1 q d)").audit().adjacencyReads(),
                "depth max is not expanded");
        // From every node at once: each start's reach is its own.
        QueryResult every = query(e, "(reach (scan v p) p lad (e) out 1 2 q d)");
        assertEquals(k * (k - 1), every.rows().size());
        assertEquals((long) k * k, every.audit().adjacencyReads());
    }

    @Test
    void cyclesReferencesAndNullStarts() {
        ShardEngine e = open(EngineTest.SETTINGS);
        Map<String, Id> ring = build(e, "c", List.of("r0", "r1", "r2", "r3", "r4"), List.of(
                new String[] {"r0", "r1"}, new String[] {"r1", "r2"}, new String[] {"r2", "r3"},
                new String[] {"r3", "r4"}, new String[] {"r4", "r0"}));
        assertEquals(List.of("r1@1", "r2@2", "r3@3", "r4@4"), reached(query(e, "(reach " + from("r0")
                + " p lad (c) out 1 64 q d)")), "round the ring once; the start is not reached again");
        assertEquals(List.of("r1@1", "r2@2", "r3@2", "r4@1"), reached(query(e, "(reach " + from("r0")
                + " p lad (c) both 1 64 q d)")), "both ways: the shortest way round");
        // A reference: each node's up is the next one.
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 4; i++) {
                t.update("v", ring.get("r" + i), Row.of("r" + i, ring.get("r" + (i + 1))));
            }
        }).committed());
        assertEquals(List.of("r2@1", "r3@2", "r4@3"), reached(query(e, "(reach " + from("r1")
                + " p lad (up) out 1 64 q d)")));
        assertEquals(List.of("r0@2", "r1@1"), reached(query(e, "(reach " + from("r2")
                + " p lad (up) in 1 64 q d)")));
        // After a left hop that found nothing, the start is null: no rows.
        QueryResult none = query(e, "(reach (expand " + from("r4")
                + " p lad (up) out - s left) s lad (c) out 1 9 q d)");
        assertEquals(0, none.rows().size());
        // Without a depth binding, only the node is bound.
        QueryResult bare = query(e, "(reach " + from("r0") + " p lad (c) out 1 2 q -)");
        assertEquals(List.of("p.id", "p.name", "p.up", "q.id", "q.name", "q.up"), bare.columns());
    }

    @Test
    void aReachPastMaxRowsNodesIsRefused() {
        ShardEngine e = open(EngineTest.SETTINGS.withMaxRows(40));
        ladder(e, "e", 20);                                     // 61 nodes
        QueryTooLarge x = assertThrows(QueryTooLarge.class,
                () -> query(e, "(reach " + from("t0") + " p lad (e) out 1 64 q d)"));
        assertTrue(x.getMessage().contains("a reach visits more than 40 nodes"), x.getMessage());
        assertEquals(30, query(e, "(reach " + from("t0") + " p lad (e) out 1 20 q d)").rows().size(),
                "within the bound, it runs");
    }
}
