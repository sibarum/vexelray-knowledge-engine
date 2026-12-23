package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §7.7 and §8.3: indexes and checks added to populated tables, built online. An index, once public,
 * equals at every snapshot the index rebuilt from the rows at that snapshot, with writers running throughout; a
 * duplicate inserted during a unique build fails the build or the insert, never neither; a crash during a build
 * resumes it, or leaves the table as it was; a building index is never read.
 */
final class BuildTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    final List<Engine> open = new ArrayList<>();
    final List<LocalDriver> drivers = new ArrayList<>();

    Engine open(FaultyFileIO io) throws IOException {
        LocalDriver d = new LocalDriver();
        drivers.add(d);
        Engine e = Hosts.open(io, EngineTest.SETTINGS, d);
        open.add(e);
        return e;
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        for (LocalDriver d : drivers) {
            if (d.failure() != null) {
                throw new AssertionError("a step failed", d.failure());
            }
        }
    }

    /** {@code count} items, {@code n} from {@code values} in turn (null for {@code null}). */
    static void fill(Engine e, int count, Integer... values) {
        for (int done = 0; done < count; ) {
            int from = done;
            int to = Math.min(count, done + 300);
            assertTrue(EntityTest.commit(e, t -> {
                for (int i = from; i < to; i++) {
                    t.insert("item", Row.of("i" + i, values[i % values.length]));
                }
            }).committed());
            done = to;
        }
    }

    /** The index read through the engine: each entry's value and row ID, in index order. */
    static List<Map.Entry<Integer, Id>> index(Txn t, String index) {
        List<Map.Entry<Integer, Id>> out = new ArrayList<>();
        try (RowCursor c = t.scanIndex(index, KeyRange.all())) {
            while (c.next()) {
                out.add(new java.util.AbstractMap.SimpleEntry<>((Integer) c.row().get(1), c.id()));
            }
        }
        return out;
    }

    /** The index rebuilt from the rows: in value order, nulls first, then by ID. */
    static List<Map.Entry<Integer, Id>> rebuilt(Txn t) {
        List<Map.Entry<Integer, Id>> out = new ArrayList<>();
        try (RowCursor c = t.scan("item")) {
            while (c.next()) {
                out.add(new java.util.AbstractMap.SimpleEntry<>((Integer) c.row().get(1), c.id()));
            }
        }
        out.sort(Comparator.comparing((Map.Entry<Integer, Id> x) -> x.getKey(),
                Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(Map.Entry::getValue));
        return out;
    }

    static void assertExact(Engine e, String index) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(rebuilt(t), index(t, index), "index " + index + " at " + t.snapshot());
        }
    }

    @Test
    void anIndexAddedToAPopulatedTableIsBuiltOverManyBatches() throws IOException {
        Engine e = open(new FaultyFileIO());
        e.ddl(Ddl.createTable(ITEM));
        fill(e, 1_000, 3, 1, null, 2, 1);                       // about four batches of 256
        assertTrue(e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))).committed());
        assertExact(e, "item_n");
        // Maintained from then on like any index.
        assertTrue(EntityTest.commit(e, t -> t.insert("item", Row.of("late", 0))).committed());
        assertExact(e, "item_n");
        // A unique one the rows allow.
        e.ddl(Ddl.createTable(TableDef.builder("tag").column("v", ColumnType.INT4).build()));
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 600; i++) {
                t.insert("tag", Row.of(i % 300 == 0 ? null : i));    // nulls never collide
            }
        }).committed());
        assertTrue(e.ddl(Ddl.addIndex("tag", new IndexDef("tag_v", List.of("v"), true))).committed());
        assertInstanceOf(Outcome.ConstraintViolated.class, EntityTest.commit(e, t -> t.insert("tag", Row.of(7))));
    }

    @Test
    void aUniqueBuildTheRowsBreakIsDroppedAndNothingChanges() throws IOException {
        Engine e = open(new FaultyFileIO());
        e.ddl(Ddl.createTable(ITEM));
        fill(e, 700, 1, 2, 3, 4, 5, 6, 7, 8, 9);
        Outcome o = e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), true)));
        String v = assertInstanceOf(Outcome.ConstraintViolated.class, o).constraint();
        assertTrue(v.contains("item_n") && v.contains("not unique"), v);
        assertEquals(ITEM, e.table("item").orElseThrow(), "dropped again");
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertThrows(EngineException.class, () -> t.scanIndex("item_n", KeyRange.all()));
        }
        assertTrue(EntityTest.commit(e, t -> t.insert("item", Row.of("x", 1))).committed(), "no longer enforced");
    }

    @Test
    void aCheckAddedToAPopulatedTableIsCheckedOnline() throws IOException {
        Engine e = open(new FaultyFileIO());
        e.ddl(Ddl.createTable(ITEM));
        fill(e, 600, 1, 2, null, 3);
        assertTrue(e.ddl(Ddl.addCheck("item", new CheckDef("positive", "(> n 0)"))).committed());
        assertInstanceOf(Outcome.ConstraintViolated.class, EntityTest.commit(e, t -> t.insert("item", Row.of("z", 0))));
        Outcome o = e.ddl(Ddl.addCheck("item", new CheckDef("small", "(< n 3)")));
        assertTrue(assertInstanceOf(Outcome.ConstraintViolated.class, o).constraint().contains("item.small"));
        assertEquals(List.of(new CheckDef("positive", "(> n 0)")), e.table("item").orElseThrow().checks());
        assertThrows(EngineException.class, () -> e.ddl(Ddl.addCheck("item", new CheckDef("bad", "(+ n 1)"))));
    }

    /** Steps a manual driver until {@code done}, or a crash. */
    static void stepUntil(ManualDriver d, CompletableFuture<?> done, FaultyFileIO io) {
        for (int i = 0; i < 100_000 && !done.isDone() && !io.crashed(); i++) {
            try {
                d.stepAll();
            } catch (RuntimeException crashed) {
                return;
            }
        }
    }

    @Test
    void aBuildingIndexIsNotReadUntilItIsPublic() throws IOException {
        Hosts.opensAlone();
        FaultyFileIO io = new FaultyFileIO();
        try (Engine setup = open(io)) {
            setup.ddl(Ddl.createTable(ITEM));
            fill(setup, 600, 1, 2, 3);
        }
        open.clear();
        ManualDriver d = new ManualDriver();
        Engine e = ShardEngine.open(io, EngineTest.SETTINGS, d);
        open.add(e);
        CompletableFuture<Outcome> added = CompletableFuture.supplyAsync(() ->
                e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))));
        boolean sawBuilding = false;
        for (int i = 0; i < 100_000 && !added.isDone(); i++) {
            d.stepAll();
            if (!sawBuilding && e.table("item").orElseThrow().indexes().size() == 1 && !added.isDone()) {
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    EngineException x = assertThrows(EngineException.class, () -> t.scanIndex("item_n", KeyRange.all()));
                    assertTrue(x.getMessage().contains("being built"), x.getMessage());
                }
                sawBuilding = true;
            }
        }
        assertTrue(sawBuilding, "the index was seen while building");
        assertTrue(added.join().committed());
        assertExact(e, "item_n");
    }

    /** §8.3: writers update, delete and insert the indexed column throughout a build. */
    @Test
    void aBuildUnderLoadIsExactAtEverySnapshotAfterIt() throws Exception {
        Engine e = open(new FaultyFileIO());
        e.ddl(Ddl.createTable(ITEM));
        fill(e, 1_200, 5, 6, 7, null);
        AtomicBoolean stop = new AtomicBoolean();
        List<CompletableFuture<Integer>> writers = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            long seed = w;
            writers.add(CompletableFuture.supplyAsync(() -> {
                Random r = new Random(seed);
                int committed = 0;
                while (!stop.get()) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        List<Id> ids = new ArrayList<>();
                        try (RowCursor c = t.scan("item")) {
                            for (int k = 0; k < 40 && c.next(); k++) {
                                if (r.nextInt(4) == 0) {
                                    ids.add(c.id());
                                }
                            }
                        }
                        for (Id id : ids) {
                            switch (r.nextInt(3)) {
                                case 0 -> t.update("item", id, Row.of("u", r.nextInt(10)));
                                case 1 -> t.delete("item", id);
                                default -> t.insert("item", Row.of("new", r.nextBoolean() ? null : r.nextInt(10)));
                            }
                        }
                        committed += t.commit(CommitOptions.none()).committed() ? 1 : 0;
                    } catch (EngineException ignored) {
                        // a schema change raced the scan; try again
                    }
                }
                return committed;
            }));
        }
        Outcome o = e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false)));
        for (int i = 0; i < 5; i++) {
            assertExact(e, "item_n");                           // snapshots after publication, writers still going
        }
        stop.set(true);
        int total = 0;
        for (CompletableFuture<Integer> w : writers) {
            total += w.get();
        }
        assertTrue(o.committed(), o.toString());
        assertTrue(total > 0, "the writers wrote");
        assertExact(e, "item_n");
    }

    /** §8.3: a duplicate inserted during a unique build fails the build or the insert, never neither. */
    @Test
    void aDuplicateDuringAUniqueBuildFailsTheBuildOrTheInsert() throws Exception {
        int failedBuilds = 0;
        for (int run = 0; run < 6; run++) {
            Engine e = open(new FaultyFileIO());
            e.ddl(Ddl.createTable(ITEM));
            assertTrue(EntityTest.commit(e, t -> {
                for (int i = 0; i < 800; i++) {
                    t.insert("item", Row.of("i", i));
                }
            }).committed());
            AtomicBoolean stop = new AtomicBoolean();
            long seed = run;
            CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
                Random r = new Random(seed);
                while (!stop.get()) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        t.insert("item", Row.of("dup", r.nextInt(1_600)));     // half of them duplicates
                        t.commit(CommitOptions.none());
                    } catch (EngineException ignored) {
                        // raced the schema change
                    }
                }
            });
            Outcome o = e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), true)));
            stop.set(true);
            writer.get();
            Map<Integer, Integer> counts = new TreeMap<>();
            try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("item")) {
                while (c.next()) {
                    counts.merge((Integer) c.row().get(1), 1, Integer::sum);
                }
            }
            boolean duplicates = counts.values().stream().anyMatch(n -> n > 1);
            if (o.committed()) {
                assertFalse(duplicates, "the build is public, so no value is held twice");
                assertExact(e, "item_n");
            } else {
                assertInstanceOf(Outcome.ConstraintViolated.class, o);
                assertTrue(duplicates, "the build failed only for a real duplicate");
                assertEquals(ITEM, e.table("item").orElseThrow());
                failedBuilds++;
            }
        }

    }

    /**
     * A crash at a random write or force during a build: after recovery the build resumes from its {@code $build} row
     * (or starts again) and the index ends public and exact, or the change that added it was lost and the table is as
     * it was. Never a half-built index in use.
     */
    @Test
    void aCrashDuringABuildResumesItOrLeavesTheTableAsItWas() throws Exception {
        int resumed = 0;
        Hosts.opensAlone();
        for (int seed = 0; seed < 16; seed++) {             // each reopen waits out max_offset
            Random r = new Random(seed);
            FaultyFileIO io = new FaultyFileIO();
            try (Engine setup = Hosts.open(io, EngineTest.SETTINGS, new LocalDriver())) {
                setup.ddl(Ddl.createTable(ITEM));
                fill(setup, 900, 1, 2, 3, null, 4);
            }
            ManualDriver d = new ManualDriver();
            Engine e = ShardEngine.open(io, EngineTest.SETTINGS, d);
            boolean early = r.nextInt(4) == 0;              // sometimes before the change is durable
            if (early) {
                io.crashAfter(1 + r.nextInt(20));
            }
            CompletableFuture<Outcome> added = CompletableFuture.supplyAsync(() ->
                    e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))));
            for (int i = 0; i < 100_000 && !early && e.table("item").orElseThrow().indexes().isEmpty(); i++) {
                d.stepAll();
            }
            if (!early) {
                io.crashAfter(1 + r.nextInt(30));
            }
            stepUntil(d, added, io);
            io.restart(EngineCrashTest.survival(r));            // power cut, crashed or not
            Engine again = open(io);
            if (again.table("item").orElseThrow().indexes().isEmpty()) {
                continue;                                       // the change was lost: the table is as it was
            }
            resumed++;
            long deadline = System.nanoTime() + 30_000_000_000L;
            while (true) {
                try (Txn t = again.begin(TxnOptions.snapshot())) {
                    index(t, "item_n");
                    break;
                } catch (EngineException building) {
                    assertTrue(building.getMessage().contains("being built"), building.getMessage());
                    assertTrue(System.nanoTime() < deadline, "the build did not finish after recovery");
                    Thread.sleep(5);
                }
            }
            assertExact(again, "item_n");
            assertTrue(Objects.equals(again.table("item").orElseThrow().indexes().getFirst().name(), "item_n"));
        }
        assertTrue(resumed > 3, "builds resumed after a crash: " + resumed);
    }
}
