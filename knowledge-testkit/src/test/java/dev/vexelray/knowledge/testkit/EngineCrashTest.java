package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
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
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.time.ManualClock;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The crash suite (slice 1 plan §8.2), through the whole engine: transactions with inserts, updates and deletes on a
 * table with a unique and a non-unique index, group commit, flushes and compactions with a short retention, all on a
 * {@link FaultyFileIO} that crashes at a random write or force, including during recovery. Deterministic: a
 * {@link ManualClock} and a {@link ManualDriver}, so a seed replays exactly. After every crash the reopened shard must
 * hold:
 *
 * <ul>
 *   <li>every commit whose outcome was acknowledged as committed;</li>
 *   <li>of the commits whose outcome was lost in the crash, some whole subset, each entirely or not at all, and nothing
 *       else: no commit partly present, and the state that of some prefix of the commit order;</li>
 *   <li>indexes that agree with the rows, unique values unique;</li>
 *   <li>idempotency that survived with it: retrying a lost commit with its key answers {@code Duplicate} if it is
 *       there, and is decided afresh, at most once, if it is not.</li>
 * </ul>
 *
 * CI runs 1,500 seeds; {@code -Dknowledge.crash.runs} and {@code -Dknowledge.crash.seed=random} as for the store's
 * suite.
 */
final class EngineCrashTest {

    static final long T0 = 1_800_000_000_000_000L;

    static final TableDef ACCT = TableDef.builder("acct")
            .column("code", ColumnType.TEXT).notNull()
            .column("grp", ColumnType.INT4).notNull()
            .column("val", ColumnType.INT8).notNull()
            .uniqueIndex("acct_code", "code")
            .index("acct_grp", "grp")
            .build();

    /** One marker row per transaction: a commit survived exactly when its marker is there. */
    static final TableDef MARK = TableDef.builder("mark").column("txn", ColumnType.INT8).notNull().build();

    /** One row change a transaction made; {@code row == null} for a delete. */
    record Effect(Id id, Row row) {
    }

    /** A transaction submitted: what it did, its idempotency key, its answer. */
    record Submitted(long marker, List<Effect> effects, List<Row> inserted, List<Effect> others, byte[] idem,
                     CompletableFuture<Outcome> answer) {
    }

    static ShardSettings settings(ManualClock clock) {
        return ShardSettings.defaults().with(clock)
                .with(new StoreConfig(new LogConfig(4 << 10, 1 << 20), 6 << 10, 512, 3, 2.0, 5))
                .withRetention(1_000_000);
    }

    @Test
    void everyAcknowledgedCommitSurvivesAndNoCommitIsPartlyPresent() throws Exception {
        int runs = Integer.getInteger("knowledge.crash.runs", 1_500);
        String seedProperty = System.getProperty("knowledge.crash.seed", "0");
        long first = seedProperty.equals("random") ? new Random().nextLong() >>> 16 : Long.parseLong(seedProperty);
        long[] totals = new long[4];
        for (long seed = first; seed < first + runs; seed++) {
            try {
                run(seed, totals);
            } catch (AssertionError | Exception e) {
                throw new AssertionError("seed " + seed + ": " + e, e);
            }
        }
        if (runs >= 100) {
            assertTrue(totals[0] > runs * 20L, "acknowledged commits checked: " + totals[0]);
            assertTrue(totals[1] > runs / 4, "crashes losing an unacknowledged commit: " + totals[1]);
            assertTrue(totals[2] > runs / 4, "crashes keeping one: " + totals[2]);
            assertTrue(totals[3] > runs / 2, "crashes during recovery: " + totals[3]);
        }
    }

    static void run(long seed, long[] totals) throws Exception {
        Random r = new Random(seed);
        ManualClock clock = new ManualClock(T0);
        FaultyFileIO io = new FaultyFileIO();
        ShardSettings settings = settings(clock);
        try (ShardEngine setup = ShardEngine.open(io, settings, new LocalDriver())) {
            setup.ddl(Ddl.createTable(ACCT));
            setup.ddl(Ddl.createTable(MARK));
        }
        Map<Id, Row> state = new HashMap<>();
        java.util.Set<Long> markers = new java.util.TreeSet<>();
        List<Submitted> unknown = new ArrayList<>();
        long[] counter = {0};
        for (int life = 0; life < 5; life++) {
            ManualDriver driver = new ManualDriver();
            ShardEngine e;
            io.crashAfter(1 + r.nextInt(30));
            try {
                e = ShardEngine.open(io, settings, driver);
            } catch (IOException | RuntimeException crashed) {
                assertTrue(io.crashed(), "opening failed without a crash: " + crashed);
                totals[3]++;
                io.restart(survival(r));
                continue;
            }
            io.crashAfter(Long.MAX_VALUE / 2);                 // check without crashing
            settle(e, driver, state, markers, unknown, totals);
            unknown.clear();

            io.crashAfter(1 + r.nextInt(r.nextBoolean() ? 40 : 400));
            List<Submitted> pending = new ArrayList<>();
            long sinceLease = 0;
            try {
                for (int step = 0; step < 200; step++) {
                    int a = r.nextInt(10);
                    if (a < 6 && pending.size() < 5) {
                        pending.add(submit(e, r, state, counter));
                    } else if (a < 9) {
                        driver.stepAll();
                        resolve(pending, state, markers, totals);
                    } else {
                        int by = r.nextInt(800_000);
                        clock.advance(by);
                        sinceLease += by;
                        if (sinceLease > 1_500_000) {
                            // Past half the lease: a read asks for its renewal, and the next step grants it. On one
                            // thread, as here, a read above the lease would wait for ever.
                            rows(e);
                            driver.stepAll();
                            resolve(pending, state, markers, totals);
                            sinceLease = 0;
                        }
                    }
                }
                driver.stepAll();
                resolve(pending, state, markers, totals);
            } catch (RuntimeException crashed) {
                assertTrue(io.crashed(), "a failure without a crash: " + crashed);
            }
            unknown.addAll(pending);                            // whatever was not answered as committed
            io.restart(survival(r));
        }
    }

    /** Begins a transaction of one to three random changes and submits it. */
    static Submitted submit(ShardEngine e, Random r, Map<Id, Row> state, long[] counter) {
        List<Effect> effects = new ArrayList<>();
        List<Row> inserted = new ArrayList<>();
        List<Effect> others = new ArrayList<>();
        Txn t = e.begin(TxnOptions.snapshot());
        List<Id> ids = new ArrayList<>(state.keySet());
        ids.sort(Comparator.naturalOrder());
        for (int k = 0; k < 1 + r.nextInt(3); k++) {
            Row row = Row.of("c" + r.nextInt(40), r.nextInt(4), counter[0]++);
            int a = r.nextInt(4);
            if (a < 2 || ids.isEmpty()) {
                Id id = t.insert("acct", row);
                effects.add(new Effect(id, row));
                inserted.add(row);
            } else if (a == 2) {
                Id id = ids.get(r.nextInt(ids.size()));
                t.update("acct", id, row);
                effects.add(new Effect(id, row));
                others.add(new Effect(id, row));
            } else {
                Id id = ids.get(r.nextInt(ids.size()));
                t.delete("acct", id);
                effects.add(new Effect(id, null));
                others.add(new Effect(id, null));
            }
        }
        long marker = counter[0]++;
        t.insert("mark", Row.of(marker));
        byte[] idem = ByteBuffer.allocate(8).putLong(marker).array();
        return new Submitted(marker, effects, inserted, others, idem,
                t.commitAsync(CommitOptions.idempotencyKey(idem)));
    }

    /** Applies the commits answered as committed, in commit order, and forgets every answered one. */
    static void resolve(List<Submitted> pending, Map<Id, Row> state, java.util.Set<Long> markers, long[] totals) {
        List<Map.Entry<Outcome.Committed, Submitted>> committed = new ArrayList<>();
        for (var it = pending.iterator(); it.hasNext(); ) {
            Submitted s = it.next();
            if (s.answer.isDone() && !s.answer.isCompletedExceptionally()) {
                Outcome o = s.answer.join();
                if (o instanceof Outcome.Committed c) {
                    committed.add(Map.entry(c, s));
                } else {
                    assertTrue(o instanceof Outcome.Conflict || o instanceof Outcome.ConstraintViolated, o.toString());
                }
                it.remove();
            }
        }
        committed.sort(Comparator.comparing(c -> c.getKey().commitTs()));
        for (var c : committed) {
            apply(state, c.getValue().effects);
            markers.add(c.getValue().marker);
            totals[0]++;
        }
    }

    static void apply(Map<Id, Row> state, List<Effect> effects) {
        for (Effect f : effects) {
            if (f.row == null) {
                state.remove(f.id);
            } else {
                state.put(f.id, f.row);
            }
        }
    }

    /**
     * After a restart: finds which lost commits survived, checks the state, the indexes and the idempotency keys, and
     * folds the survivors into the model.
     */
    static void settle(ShardEngine e, ManualDriver driver, Map<Id, Row> state, java.util.Set<Long> markers,
                       List<Submitted> unknown, long[] totals) {
        // Which lost commits survived, exactly: their markers.
        java.util.Set<Long> present = new java.util.TreeSet<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("mark")) {
            while (c.next()) {
                present.add((Long) c.row().get(0));
            }
        }
        int found = 0;
        java.util.Set<Long> expected = new java.util.TreeSet<>(markers);
        for (int i = 0; i < unknown.size(); i++) {
            if (present.contains(unknown.get(i).marker)) {
                found |= 1 << i;
                expected.add(unknown.get(i).marker);
            }
        }
        assertEquals(expected, present, "markers: every acknowledged commit's, some lost ones', nothing else");
        // Survivors from one batch write disjoint rows, so their order does not matter; apply them whole.
        for (int i = 0; i < unknown.size(); i++) {
            boolean survived = (found >> i & 1) != 0;
            totals[survived ? 2 : 1]++;
            if (survived) {
                apply(state, unknown.get(i).effects);
                markers.add(unknown.get(i).marker);
            }
        }
        Map<Id, Row> actual = rows(e);
        if (!actual.equals(state)) {
            fail("the recovered rows are not the acknowledged commits and the surviving lost ones, whole:\n  model "
                    + new TreeMap<>(state) + "\n  found " + new TreeMap<>(actual));
        }
        checkIndexes(e, actual);

        // Retry each lost commit with its key: a survivor's key must answer Duplicate of a commit.
        for (int i = 0; i < unknown.size(); i++) {
            Submitted s = unknown.get(i);
            boolean survived = (found >> i & 1) != 0;
            Txn t = e.begin(TxnOptions.snapshot());
            List<Effect> effects = new ArrayList<>();
            for (Row row : s.inserted) {
                effects.add(new Effect(t.insert("acct", row), row));
            }
            for (Effect f : s.others) {
                if (state.containsKey(f.id)) {
                    if (f.row == null) {
                        t.delete("acct", f.id);
                    } else {
                        t.update("acct", f.id, f.row);
                    }
                    effects.add(f);
                }
            }
            t.insert("mark", Row.of(s.marker));
            CompletableFuture<Outcome> answer = t.commitAsync(CommitOptions.idempotencyKey(s.idem));
            driver.runUntilIdle();
            Outcome o = answer.join();
            if (survived) {
                Outcome.Duplicate d = assertInstanceOf(Outcome.Duplicate.class, o, "a surviving commit's retry");
                assertTrue(d.original().committed(), d.toString());
            } else if (o.committed() && !(o instanceof Outcome.Duplicate)) {
                apply(state, effects);
                markers.add(s.marker);
            } else if (o instanceof Outcome.Duplicate d) {
                assertTrue(!d.original().committed(), "a lost commit remembered as committed: " + d);
            }
        }
        assertEquals(new TreeMap<>(state), new TreeMap<>(rows(e)), "after the retries");
    }

    static Map<Id, Row> rows(ShardEngine e) {
        Map<Id, Row> out = new HashMap<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("acct")) {
            while (c.next()) {
                out.put(c.id(), c.row());
            }
        }
        return out;
    }

    /** Both indexes hold exactly the rows' entries, and codes are unique. */
    static void checkIndexes(ShardEngine e, Map<Id, Row> rows) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Map<String, Id> codes = new HashMap<>();
            for (Map.Entry<Id, Row> row : rows.entrySet()) {
                Id before = codes.put((String) row.getValue().get(0), row.getKey());
                assertEquals(null, before, "two rows share a unique code");
            }
            assertEquals(rows.size(), count(t, "acct_code", KeyRange.all()));
            assertEquals(rows.size(), count(t, "acct_grp", KeyRange.all()));
            for (Map.Entry<String, Id> c : codes.entrySet()) {
                try (RowCursor cur = t.scanIndex("acct_code", KeyRange.equal(c.getKey()))) {
                    assertTrue(cur.next());
                    assertEquals(c.getValue(), cur.id());
                }
            }
        }
    }

    static int count(Txn t, String index, KeyRange range) {
        int n = 0;
        try (RowCursor c = t.scanIndex(index, range)) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    /** Random losses at a crash: anything from nothing to everything unforced, sometimes torn. */
    static FaultyFileIO.Survival survival(Random r) {
        int mode = r.nextInt(4);
        return new FaultyFileIO.Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return mode == 0 ? 0 : mode == 1 ? pending : r.nextInt(pending + 1);
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return mode == 0 ? 0 : mode == 1 ? unforced : r.nextInt(unforced + 1);
            }

            @Override
            public boolean damaged(String name) {
                return mode >= 2 && r.nextBoolean();
            }
        };
    }
}
