package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.2 and slice 3 plan §8.3: the crash suite with references, a hierarchy, an extension, edge entities
 * (co-located and not) and schema changes. A shard on a {@link FaultyFileIO} runs transactions that insert, re-point
 * and delete references under each delete rule, write children under parents and delete parents with their subtrees,
 * add edges and delete their ends, promote and demote, and, alongside, an index or a check added online; it crashes
 * at a random write or force, and power returns with a random part of what was not forced. After recovery: every
 * acknowledged commit is there; no reference, parent, edge end or extension base is missing; every row of a
 * hierarchical table, co-located edges included, is found by its ID; every index, the one being built included once
 * it is public, holds exactly the rows of its table.
 */
final class EntityCrashTest {

    static final List<TableDef> TABLES = List.of(
            TableDef.builder("hot").column("name", ColumnType.TEXT).build(),
            TableDef.builder("r_restrict").column("t", ColumnType.ID).notNull().references("hot", DeleteRule.RESTRICT)
                    .build(),
            TableDef.builder("r_cascade").column("t", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE)
                    .build(),
            TableDef.builder("r_null").column("t", ColumnType.ID).references("hot", DeleteRule.SET_NULL)
                    .column("n", ColumnType.INT4).build(),
            TableDef.builder("box").column("name", ColumnType.TEXT).notNull().build(),
            TableDef.builder("item").column("box", ColumnType.ID).notNull().references("box", DeleteRule.CASCADE)
                    .parent().column("q", ColumnType.INT4).index("item_q", "q").build(),
            TableDef.builder("tag").column("label", ColumnType.TEXT).extensionOf("box").build(),
            TableDef.builder("link")                         // an edge co-located under a box, to a hot row
                    .column("box", ColumnType.ID).notNull().references("box", DeleteRule.CASCADE).parent().source()
                    .column("to", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).target().build(),
            TableDef.builder("knows")                        // an edge between hot rows, not co-located
                    .column("a", ColumnType.ID).notNull().references("hot", DeleteRule.CASCADE).source()
                    .column("b", ColumnType.ID).notNull().references("hot", DeleteRule.RESTRICT).target().build(),
            TableDef.builder("mark").column("n", ColumnType.INT8).notNull().uniqueIndex("mark_n", "n").build());

    /** The references, as table, column index and target table. */
    static final List<String[]> REFS = List.of(new String[] {"r_restrict", "0", "hot"},
            new String[] {"r_cascade", "0", "hot"}, new String[] {"r_null", "0", "hot"}, new String[] {"item", "0", "box"},
            new String[] {"link", "0", "box"}, new String[] {"link", "1", "hot"}, new String[] {"knows", "0", "hot"},
            new String[] {"knows", "1", "hot"});

    record Pending(long mark, CompletableFuture<Outcome> outcome) {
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

    /** One random transaction of one to three changes, with a marker row; empty if a change was refused at once. */
    static Optional<Pending> submit(ShardEngine e, Random r, long mark) {
        Txn t = e.begin(TxnOptions.snapshot());
        try {
            List<Id> hot = new ArrayList<>(ids(t, "hot"));
            List<Id> boxes = new ArrayList<>(ids(t, "box"));
            for (int k = 1 + r.nextInt(3); k > 0; k--) {
                switch (r.nextInt(11)) {
                    case 0 -> t.insert("hot", Row.of("h"));
                    case 1 -> {
                        if (!hot.isEmpty()) {
                            t.delete("hot", hot.get(r.nextInt(hot.size())));
                        }
                    }
                    case 2, 3 -> {
                        if (!hot.isEmpty()) {
                            String[] ref = REFS.get(r.nextInt(3));
                            Id target = hot.get(r.nextInt(hot.size()));
                            t.insert(ref[0], ref[0].equals("r_null") ? Row.of(target, r.nextInt(5)) : Row.of(target));
                        }
                    }
                    case 4 -> t.insert("box", Row.of("b" + r.nextInt(9)));
                    case 5, 6 -> {
                        if (!boxes.isEmpty()) {
                            t.insert("item", Row.of(boxes.get(r.nextInt(boxes.size())), r.nextInt(5)));
                        }
                    }
                    case 7 -> {
                        if (!boxes.isEmpty()) {
                            t.delete("box", boxes.get(r.nextInt(boxes.size())));
                        }
                    }
                    case 9 -> {                                 // an edge, co-located or not
                        if (!hot.isEmpty() && !boxes.isEmpty()) {
                            Id to = hot.get(r.nextInt(hot.size()));
                            if (r.nextBoolean()) {
                                t.insert("link", Row.of(boxes.get(r.nextInt(boxes.size())), to));
                            } else {
                                t.insert("knows", Row.of(hot.get(r.nextInt(hot.size())), to));
                            }
                        }
                    }
                    default -> {
                        if (!boxes.isEmpty()) {
                            Id box = boxes.get(r.nextInt(boxes.size()));
                            if (r.nextBoolean()) {
                                t.update("tag", box, Row.of("t" + r.nextInt(3)));
                            } else {
                                t.delete("tag", box);
                            }
                        }
                    }
                }
            }
            t.insert("mark", Row.of(mark));
            return Optional.of(new Pending(mark, t.commitAsync(CommitOptions.none())));
        } catch (EngineException refused) {
            t.close();                                      // a parent missing in this view: nothing submitted
            return Optional.empty();
        }
    }

    @Test
    void afterACrashReferencesHierarchiesExtensionsAndIndexesAreWhole() throws Exception {
        int runs = Integer.getInteger("knowledge.crash.entity.runs", 30);
        int crashed = 0;
        int built = 0;
        for (int seed = 0; seed < runs; seed++) {
            Random r = new Random(seed);
            FaultyFileIO io = new FaultyFileIO();
            try (ShardEngine setup = ShardEngine.open(io, EngineTest.SETTINGS, new LocalDriver())) {
                TABLES.forEach(d -> setup.ddl(Ddl.createTable(d)));
                assertTrue(EntityTest.commit(setup, t -> {
                    for (int i = 0; i < 4; i++) {
                        Id h = t.insert("hot", Row.of("h" + i));
                        t.insert("r_null", Row.of(h, i));
                        Id b = t.insert("box", Row.of("b" + i));
                        t.insert("item", Row.of(b, i));
                    }
                }).committed());
            }
            ManualDriver d = new ManualDriver();
            ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, d);
            io.crashAfter(1 + r.nextInt(r.nextBoolean() ? 60 : 400));
            Ddl change = r.nextBoolean() ? Ddl.addIndex("r_null", new IndexDef("r_null_n", List.of("n"), false))
                    : Ddl.addCheck("box", new CheckDef("named", "(not (= name \"\"))"));
            CompletableFuture<Outcome> ddl = r.nextBoolean() ? CompletableFuture.supplyAsync(() -> e.ddl(change))
                    : CompletableFuture.completedFuture(null);
            List<Pending> pending = new ArrayList<>();
            Set<Long> acked = new HashSet<>();
            long mark = 0;
            try {
                for (int step = 0; step < 300 && !io.crashed(); step++) {
                    if (r.nextInt(3) > 0 && pending.size() < 4) {
                        submit(e, r, mark++).ifPresent(pending::add);
                    } else {
                        d.stepAll();
                        for (var it = pending.iterator(); it.hasNext(); ) {
                            Pending p = it.next();
                            if (p.outcome().isDone()) {
                                it.remove();
                                if (!p.outcome().isCompletedExceptionally() && p.outcome().join().committed()) {
                                    acked.add(p.mark());
                                }
                            }
                        }
                    }
                }
            } catch (RuntimeException failed) {
                assertTrue(io.crashed(), "a failure without a crash: " + failed);
            }
            crashed += io.crashed() ? 1 : 0;
            io.restart(EngineCrashTest.survival(r));        // power cut, crashed or not
            LocalDriver ld = new LocalDriver();
            try (ShardEngine again = ShardEngine.open(io, EngineTest.SETTINGS, ld)) {
                built += awaitBuilds(again) ? 1 : 0;
                check(again, acked, "seed " + seed);
            }
            if (ld.failure() != null) {
                throw new AssertionError("a step failed after recovery, seed " + seed, ld.failure());
            }
            ddl.cancel(true);
        }
        assertTrue(crashed > runs / 2, "too few runs crashed: " + crashed);
        assertTrue(built > 0, "no recovered run had a build in it");
    }

    /** Waits until no index is being built; answers whether one was, at first. */
    static boolean awaitBuilds(ShardEngine e) throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        boolean waited = false;
        while (true) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                if (e.table("r_null").orElseThrow().indexes().isEmpty()) {
                    return waited;
                }
                t.scanIndex("r_null_n", KeyRange.all());
                return true;
            } catch (EngineException building) {
                assertTrue(building.getMessage().contains("being built"), building.getMessage());
                assertTrue(System.nanoTime() < deadline, "a build did not finish after recovery");
                waited = true;
                Thread.sleep(5);
            }
        }
    }

    static void check(ShardEngine e, Set<Long> acked, String what) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Set<Long> marks = new HashSet<>();
            try (RowCursor c = t.scan("mark")) {
                while (c.next()) {
                    marks.add((Long) c.row().get(0));
                }
            }
            assertTrue(marks.containsAll(acked), what + ": acknowledged commits lost");
            // Every reference, parent, edge end and extension base resolves.
            for (String[] ref : REFS) {
                Set<Id> targets = ids(t, ref[2]);
                int column = Integer.parseInt(ref[1]);
                try (RowCursor c = t.scan(ref[0])) {
                    while (c.next()) {
                        if (c.row().get(column) instanceof Id target) {
                            assertTrue(targets.contains(target), what + ": " + ref[0] + " " + c.id() + " -> " + target);
                        }
                    }
                }
            }
            assertTrue(ids(t, "box").containsAll(ids(t, "tag")), what + ": an extension without its base");
            // Every row of a hierarchy, co-located edges included, is found by its ID, through the ID index.
            for (String table : List.of("item", "link")) {
                try (RowCursor c = t.scan(table)) {
                    while (c.next()) {
                        assertEquals(Optional.of(c.row()), t.get(table, c.id()), what + ": " + table + " " + c.id()
                                + " by ID");
                    }
                }
            }
            // Every index holds exactly its table's rows, once each.
            for (TableDef def : TABLES) {
                TableDef now = e.table(def.name()).orElseThrow();
                Set<Id> rows = ids(t, def.name());
                for (IndexDef index : now.allIndexes()) {
                    List<Id> entries = new ArrayList<>();
                    try (RowCursor c = t.scanIndex(index.name(), KeyRange.all())) {
                        while (c.next()) {
                            entries.add(c.id());
                        }
                    }
                    assertEquals(rows.size(), entries.size(), what + ": index " + index.name() + " entries");
                    assertEquals(rows, new HashSet<>(entries), what + ": index " + index.name());
                }
            }
            // A check that is public holds for every row.
            if (!e.table("box").orElseThrow().checks().isEmpty()) {
                try (RowCursor c = t.scan("box")) {
                    while (c.next()) {
                        assertTrue(!"".equals(c.row().get(0)), what + ": a box breaks its check");
                    }
                }
            }
        }
    }
}
