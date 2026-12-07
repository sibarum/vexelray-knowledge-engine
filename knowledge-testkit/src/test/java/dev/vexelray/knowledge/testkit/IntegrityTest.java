package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.3 and slice 3 plan §8.3, referential integrity: writers on a {@link LocalDriver} insert, re-point
 * and delete references over a few hot targets, with each delete rule, and delete and recreate the targets, while a
 * checker reads snapshot after snapshot. No snapshot ever holds a reference to a missing row, and every refusal is a
 * real one: a conflict names what it lost to, committed after its snapshot, and a violation names the constraint. Run
 * once over plain references and once over edge entities, co-located and not, one of them an edge to an edge, where
 * the checker also traverses the graph and finds every edge from both its ends.
 */
final class IntegrityTest {

    static final TableDef HOT = TableDef.builder("hot").column("name", ColumnType.TEXT).build();

    /** The referring tables, one per delete rule. */
    static final List<TableDef> REFERRERS = List.of(
            TableDef.builder("r_restrict").column("t", ColumnType.ID).notNull().references("hot", DeleteRule.RESTRICT)
                    .build(),
            TableDef.builder("r_cascade").column("t", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE)
                    .build(),
            TableDef.builder("r_null").column("t", ColumnType.ID).references("hot", DeleteRule.SET_NULL).build());

    /**
     * The edge tables: co-located under a source that cascades, with a target that restricts; cascading both ways;
     * a source that restricts; and an edge whose target is an edge, so deleting a node cascades through two tables.
     */
    static final List<TableDef> EDGES = List.of(
            TableDef.builder("e_col")
                    .column("a", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).parent().source()
                    .column("b", ColumnType.ID).notNull().references("hot", DeleteRule.RESTRICT).target().build(),
            TableDef.builder("e_cascade")
                    .column("a", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).source()
                    .column("b", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).target().build(),
            TableDef.builder("e_restrict")
                    .column("a", ColumnType.ID).notNull().references("hot", DeleteRule.RESTRICT).source()
                    .column("b", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).target().build(),
            TableDef.builder("e_on")
                    .column("a", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).source()
                    .column("b", ColumnType.ID).notNull().references("e_cascade", DeleteRule.CASCADE).target().build());

    /** The edge tables from a node to a node. */
    static final List<String> NODE_TO_NODE = List.of("e_col", "e_cascade", "e_restrict");

    static final GraphDef GRAPH = new GraphDef("h", List.of("hot", "e_cascade"),
            EDGES.stream().map(d -> GraphDef.Label.edge(d.name())).toList());

    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Set<Id> ids(Txn t, String table) {
        Set<Id> out = new HashSet<>();
        try (RowCursor c = t.scan(table)) {
            while (c.next()) {
                out.add(c.id());
            }
        }
        return out;
    }

    /** The references of {@code tables} to missing rows in one snapshot, described. */
    static List<String> dangling(Txn t, List<TableDef> tables) {
        List<String> out = new ArrayList<>();
        for (TableDef r : tables) {
            for (RefDef ref : r.references()) {
                Set<Id> targets = ids(t, ref.target());
                int column = r.columnIndex(ref.column());
                try (RowCursor c = t.scan(r.name())) {
                    while (c.next()) {
                        if (c.row().get(column) instanceof Id target && !targets.contains(target)) {
                            out.add(r.name() + "." + ref.column() + " " + c.id() + " -> " + target + " at "
                                    + t.snapshot());
                        }
                    }
                }
            }
        }
        return out;
    }

    /** One random change of a writer's transaction. */
    interface Change {
        void apply(Txn t, Random r, List<Id> hot);
    }

    /**
     * Four writers of at least 250 transactions of one or two changes each, and a checker reading snapshots until they
     * are done; answers the problems found.
     */
    List<String> hammer(List<TableDef> tables, GraphDef graph, Change change, Function<Txn, List<String>> check)
            throws Exception {
        driver = new LocalDriver();
        Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        e.ddl(Ddl.createTable(HOT));
        tables.forEach(r -> assertTrue(e.ddl(Ddl.createTable(r)).committed(), r.name()));
        if (graph != null) {
            assertTrue(e.ddl(Ddl.createGraph(graph)).committed());
        }
        List<Id> hot = new CopyOnWriteArrayList<>();
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 6; i++) {
                hot.add(t.insert("hot", Row.of("h" + i)));
            }
        }).committed());
        Map<String, AtomicInteger> outcomes = new ConcurrentHashMap<>();
        AtomicBoolean stop = new AtomicBoolean();
        List<String> problems = new CopyOnWriteArrayList<>();
        AtomicInteger checks = new AtomicInteger();
        CompletableFuture<Void> checker = CompletableFuture.runAsync(() -> {
            while (!stop.get()) {
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    problems.addAll(check.apply(t));
                    checks.incrementAndGet();
                }
            }
        });
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            long seed = w;
            writers.add(CompletableFuture.runAsync(() -> {
                Random r = new Random(seed);
                for (int n = 0; n < 250 || n < 2_500 && !seenEnough(outcomes); n++) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        Timestamp snapshot = t.snapshot();
                        for (int k = 1 + r.nextInt(2); k > 0; k--) {
                            change.apply(t, r, hot);
                        }
                        Outcome o = t.commit(CommitOptions.none());
                        outcomes.computeIfAbsent(o.getClass().getSimpleName(), x -> new AtomicInteger())
                                .incrementAndGet();
                        if (o instanceof Outcome.Conflict(List<String> rows, Timestamp winner)
                                && (rows.isEmpty() || !winner.isAfter(snapshot))) {
                            problems.add("a conflict with nothing after its snapshot: " + o);
                        }
                        if (o instanceof Outcome.ConstraintViolated(String what)
                                && !(what.contains("restricted") || what.contains("does not exist"))) {
                            problems.add("an unexpected violation: " + what);
                        }
                    } catch (EngineException ex) {
                        problems.add("a writer failed: " + ex);
                    }
                }
            }));
        }
        for (CompletableFuture<Void> w : writers) {
            w.get();
        }
        stop.set(true);
        checker.get();
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            problems.addAll(check.apply(t));
        }
        assertTrue(checks.get() > 10, "too few snapshots checked: " + checks);
        for (String kind : OUTCOMES) {
            assertTrue(outcomes.getOrDefault(kind, new AtomicInteger()).get() > 10,
                    "too few outcomes of " + kind + ": " + outcomes);
        }
        return problems;
    }

    static final List<String> OUTCOMES = List.of("Committed", "Conflict", "ConstraintViolated");

    /**
     * Whether every outcome has been seen more than ten times. How many conflicts four writers meet depends on how
     * their commits interleave, which differs between hosts (a daemon's commit waits for its sequencer's next call),
     * so the writers go on past their 250 until it holds, up to ten times as many (slice R plan W4).
     */
    static boolean seenEnough(Map<String, AtomicInteger> outcomes) {
        for (String kind : OUTCOMES) {
            if (outcomes.getOrDefault(kind, new AtomicInteger()).get() <= 10) {
                return false;
            }
        }
        return true;
    }

    /** A random row of {@code table} in this view, or null. */
    static Id any(Txn t, String table, Random r) {
        List<Id> rows = new ArrayList<>(ids(t, table));
        return rows.isEmpty() ? null : rows.get(r.nextInt(rows.size()));
    }

    @Test
    void noSnapshotEverHoldsADanglingReference() throws Exception {
        assertEquals(List.of(), hammer(REFERRERS, null, (t, r, hot) -> {
            TableDef ref = REFERRERS.get(r.nextInt(REFERRERS.size()));
            Id target = hot.get(r.nextInt(hot.size()));
            switch (r.nextInt(6)) {
                case 0, 1 -> t.insert(ref.name(), Row.of(target));
                case 2 -> {                                         // re-point one
                    Id row = any(t, ref.name(), r);
                    if (row != null) {
                        t.update(ref.name(), row, Row.of(target));
                    }
                }
                case 3 -> t.delete("hot", target);
                case 4 -> hot.add(t.insert("hot", Row.of("new")));
                default -> {
                    Id row = any(t, ref.name(), r);
                    if (row != null) {
                        t.delete(ref.name(), row);
                    }
                }
            }
        }, t -> dangling(t, REFERRERS)));
    }

    /**
     * Every edge from a node to a node, found going out from every node and going in to every node: as many hops each
     * way as there are such edges, so no hop reaches a missing node or misses an edge.
     */
    static List<String> traversed(Txn t) {
        long edges = NODE_TO_NODE.stream().mapToLong(table -> ids(t, table).size()).sum();
        List<String> out = new ArrayList<>();
        for (Rel.Direction d : List.of(Rel.Direction.OUT, Rel.Direction.IN)) {
            long hops = t.query(new Rel.Expand(new Rel.Scan("hot", "n"), "n", "h", NODE_TO_NODE, d, null, "m",
                    Rel.JoinKind.INNER)).rows().size();
            if (hops != edges) {
                out.add(hops + " hops " + d + " over " + edges + " edges at " + t.snapshot());
            }
        }
        return out;
    }

    @Test
    void noSnapshotEverHoldsAnEdgeToAMissingNode() throws Exception {
        assertEquals(List.of(), hammer(EDGES, GRAPH, (t, r, hot) -> {
            TableDef edge = EDGES.get(r.nextInt(EDGES.size()));
            Id a = hot.get(r.nextInt(hot.size()));
            Id b = edge.name().equals("e_on") ? any(t, "e_cascade", r) : hot.get(r.nextInt(hot.size()));
            switch (r.nextInt(7)) {
                case 0, 1 -> {
                    if (b != null) {
                        t.insert(edge.name(), Row.of(a, b));
                    }
                }
                case 2 -> {                                         // re-point one end; a co-located edge its target
                    Id row = any(t, edge.name(), r);
                    if (row != null && b != null) {
                        Row was = t.get(edge.name(), row).orElseThrow();
                        boolean source = !edge.coLocated() && r.nextBoolean();
                        t.update(edge.name(), row, source ? Row.of(a, was.get(1)) : Row.of(was.get(0), b));
                    }
                }
                case 3, 4 -> t.delete("hot", a);
                case 5 -> hot.add(t.insert("hot", Row.of("new")));
                default -> {
                    Id row = any(t, edge.name(), r);
                    if (row != null) {
                        t.delete(edge.name(), row);
                    }
                }
            }
        }, t -> {
            List<String> problems = new ArrayList<>(dangling(t, EDGES));
            problems.addAll(traversed(t));
            return problems;
        }));
    }
}
