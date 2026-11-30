package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.3, referential integrity: writers on a {@link LocalDriver} insert, re-point and delete references
 * over a few hot targets, with each delete rule, and delete and recreate the targets, while a checker reads snapshot
 * after snapshot. No snapshot ever holds a reference to a missing row, and every refusal is a real one: a conflict
 * names what it lost to, committed after its snapshot, and a violation names the constraint.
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

    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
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

    /** The references to missing rows in one snapshot, described. */
    static List<String> dangling(Txn t) {
        Set<Id> hot = ids(t, "hot");
        List<String> out = new ArrayList<>();
        for (TableDef r : REFERRERS) {
            try (RowCursor c = t.scan(r.name())) {
                while (c.next()) {
                    if (c.row().get(0) instanceof Id target && !hot.contains(target)) {
                        out.add(r.name() + " " + c.id() + " -> " + target + " at " + t.snapshot());
                    }
                }
            }
        }
        return out;
    }

    @Test
    void noSnapshotEverHoldsADanglingReference() throws Exception {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        e.ddl(Ddl.createTable(HOT));
        REFERRERS.forEach(r -> e.ddl(Ddl.createTable(r)));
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
                    problems.addAll(dangling(t));
                    checks.incrementAndGet();
                }
            }
        });
        List<CompletableFuture<Void>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            long seed = w;
            writers.add(CompletableFuture.runAsync(() -> {
                Random r = new Random(seed);
                for (int n = 0; n < 250; n++) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        Timestamp snapshot = t.snapshot();
                        for (int k = 1 + r.nextInt(2); k > 0; k--) {
                            TableDef ref = REFERRERS.get(r.nextInt(REFERRERS.size()));
                            Id target = hot.get(r.nextInt(hot.size()));
                            switch (r.nextInt(6)) {
                                case 0, 1 -> t.insert(ref.name(), Row.of(target));
                                case 2 -> {                         // re-point one
                                    List<Id> rows = new ArrayList<>(ids(t, ref.name()));
                                    if (!rows.isEmpty()) {
                                        t.update(ref.name(), rows.get(r.nextInt(rows.size())), Row.of(target));
                                    }
                                }
                                case 3 -> t.delete("hot", target);
                                case 4 -> hot.add(t.insert("hot", Row.of("new")));
                                default -> {
                                    List<Id> rows = new ArrayList<>(ids(t, ref.name()));
                                    if (!rows.isEmpty()) {
                                        t.delete(ref.name(), rows.get(r.nextInt(rows.size())));
                                    }
                                }
                            }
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
            problems.addAll(dangling(t));
        }
        assertEquals(List.of(), problems);
        assertTrue(checks.get() > 10, "too few snapshots checked: " + checks);
        for (String kind : List.of("Committed", "Conflict", "ConstraintViolated")) {
            assertTrue(outcomes.getOrDefault(kind, new AtomicInteger()).get() > 10,
                    "too few outcomes of " + kind + ": " + outcomes);
        }
    }
}
