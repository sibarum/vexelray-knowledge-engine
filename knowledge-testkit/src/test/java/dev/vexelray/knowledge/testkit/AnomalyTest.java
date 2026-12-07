package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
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
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 1 plan §8.3, the checks S5 needs: no lost updates, and every snapshot read consistent, under concurrent
 * transactions on a shard stepped by a {@link LocalDriver}. (The full anomaly suite, with recorded histories and write
 * skew, is S7.)
 */
final class AnomalyTest {

    static final TableDef COUNTER = TableDef.builder("counter").column("n", ColumnType.INT8).notNull().build();
    static final TableDef ACCOUNT = TableDef.builder("account").column("balance", ColumnType.INT8).notNull().build();

    /** Concurrent increments of one row, retried on conflict: the final value is the number that committed. */
    @Test
    void noUpdateIsLost() throws Exception {
        LocalDriver driver = new LocalDriver();
        try (Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver)) {
            e.ddl(Ddl.createTable(COUNTER));
            Id id;
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                id = t.insert("counter", Row.of(0L));
                t.commit(CommitOptions.none());
            }
            AtomicInteger committed = new AtomicInteger();
            AtomicInteger conflicts = new AtomicInteger();
            List<Thread> threads = new ArrayList<>();
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            for (int w = 0; w < 8; w++) {
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        for (int i = 0; i < 60; i++) {
                            while (true) {
                                try (Txn t = e.begin(TxnOptions.snapshot())) {
                                    long n = (Long) t.get("counter", id).orElseThrow().get(0);
                                    t.update("counter", id, Row.of(n + 1));
                                    Outcome o = t.commit(CommitOptions.none());
                                    if (o.committed()) {
                                        committed.incrementAndGet();
                                        break;
                                    }
                                    conflicts.incrementAndGet();
                                }
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            for (Thread t : threads) {
                t.join();
            }
            assertTrue(errors.isEmpty(), errors.toString());
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals((long) committed.get(), t.get("counter", id).orElseThrow().get(0));
            }
            assertEquals(480, committed.get());
            assertTrue(conflicts.get() > 0, "the writers never contended; the test proved nothing");
        }
        if (driver.failure() != null) {
            throw new AssertionError(driver.failure());
        }
    }

    /**
     * Transfers between accounts while readers scan them all: every snapshot shows the same total, and reading twice
     * in one transaction shows the same balances, though transfers commit in between.
     */
    @Test
    void everySnapshotIsConsistent() throws Exception {
        LocalDriver driver = new LocalDriver();
        try (Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver)) {
            e.ddl(Ddl.createTable(ACCOUNT));
            List<Id> accounts = new ArrayList<>();
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int i = 0; i < 10; i++) {
                    accounts.add(t.insert("account", Row.of(100L)));
                }
                t.commit(CommitOptions.none());
            }
            AtomicBoolean done = new AtomicBoolean();
            AtomicInteger transfers = new AtomicInteger();
            AtomicInteger reads = new AtomicInteger();
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            List<Thread> threads = new ArrayList<>();
            for (int w = 0; w < 6; w++) {
                long seed = w;
                threads.add(Thread.ofPlatform().start(() -> {
                    Random r = new Random(seed);
                    try {
                        for (int i = 0; i < 80; i++) {
                            Id from = accounts.get(r.nextInt(10));
                            Id to = accounts.get(r.nextInt(10));
                            if (from.equals(to)) {
                                continue;
                            }
                            long amount = r.nextInt(20);
                            try (Txn t = e.begin(TxnOptions.snapshot())) {
                                long a = (Long) t.get("account", from).orElseThrow().get(0);
                                long b = (Long) t.get("account", to).orElseThrow().get(0);
                                t.update("account", from, Row.of(a - amount));
                                t.update("account", to, Row.of(b + amount));
                                if (t.commit(CommitOptions.none()).committed()) {
                                    transfers.incrementAndGet();
                                }
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            List<Thread> readers = new ArrayList<>();
            for (int rd = 0; rd < 3; rd++) {
                readers.add(Thread.ofPlatform().start(() -> {
                    try {
                        while (!done.get()) {
                            try (Txn t = e.begin(TxnOptions.snapshot())) {
                                Map<Id, Long> first = balances(t);
                                assertEquals(1000L, first.values().stream().mapToLong(Long::longValue).sum(),
                                        "a snapshot's total");
                                Thread.yield();
                                assertEquals(first, balances(t), "a second read in the same snapshot");
                                reads.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            for (Thread t : threads) {
                t.join();
            }
            done.set(true);
            for (Thread t : readers) {
                t.join();
            }
            assertTrue(errors.isEmpty(), errors.toString());
            assertTrue(transfers.get() > 100 && reads.get() > 10, transfers + " transfers, " + reads + " reads");
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals(1000L, balances(t).values().stream().mapToLong(Long::longValue).sum());
            }
        }
        if (driver.failure() != null) {
            throw new AssertionError(driver.failure());
        }
    }

    static final TableDef ITEM = TableDef.builder("item")
            .column("bucket", ColumnType.INT4).notNull()
            .index("item_bucket", "bucket")
            .build();

    /**
     * Rows move between buckets, so their index entries move, while readers scan the index bucket by bucket: every
     * snapshot finds each row in exactly one bucket, the one its row holds, and scanning again finds the same.
     */
    @Test
    void indexScansAreConsistentSnapshots() throws Exception {
        LocalDriver driver = new LocalDriver();
        try (Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver)) {
            e.ddl(Ddl.createTable(ITEM));
            List<Id> items = new ArrayList<>();
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int i = 0; i < 20; i++) {
                    items.add(t.insert("item", Row.of(i % 4)));
                }
                t.commit(CommitOptions.none());
            }
            AtomicBoolean done = new AtomicBoolean();
            AtomicInteger moves = new AtomicInteger();
            AtomicInteger reads = new AtomicInteger();
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            List<Thread> writers = new ArrayList<>();
            for (int w = 0; w < 5; w++) {
                long seed = 100 + w;
                writers.add(Thread.ofPlatform().start(() -> {
                    Random r = new Random(seed);
                    try {
                        for (int i = 0; i < 80; i++) {
                            try (Txn t = e.begin(TxnOptions.snapshot())) {
                                for (int k = 0; k < 2; k++) {
                                    t.update("item", items.get(r.nextInt(items.size())), Row.of(r.nextInt(4)));
                                }
                                if (t.commit(CommitOptions.none()).committed()) {
                                    moves.incrementAndGet();
                                }
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            List<Thread> readers = new ArrayList<>();
            for (int rd = 0; rd < 3; rd++) {
                readers.add(Thread.ofPlatform().start(() -> {
                    try {
                        while (!done.get()) {
                            try (Txn t = e.begin(TxnOptions.snapshot())) {
                                Map<Id, Integer> first = buckets(t);
                                assertEquals(new java.util.TreeSet<>(items), first.keySet(), "each row in one bucket");
                                Thread.yield();
                                assertEquals(first, buckets(t), "a second scan in the same snapshot");
                                reads.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }
            for (Thread t : writers) {
                t.join();
            }
            done.set(true);
            for (Thread t : readers) {
                t.join();
            }
            assertTrue(errors.isEmpty(), errors.toString());
            assertTrue(moves.get() > 100 && reads.get() > 10, moves + " moves, " + reads + " reads");
        }
        if (driver.failure() != null) {
            throw new AssertionError(driver.failure());
        }
    }

    /** Every row found by scanning each bucket's index entries, checking the row holds that bucket. */
    static Map<Id, Integer> buckets(Txn t) {
        Map<Id, Integer> out = new TreeMap<>();
        for (int b = 0; b < 4; b++) {
            try (RowCursor c = t.scanIndex("item_bucket", KeyRange.equal(b))) {
                while (c.next()) {
                    assertEquals(b, c.row().get(0), "the index entry and the row agree");
                    Integer before = out.put(c.id(), b);
                    if (before != null) {
                        throw new AssertionError(c.id() + " in buckets " + before + " and " + b);
                    }
                }
            }
        }
        return out;
    }

    static Map<Id, Long> balances(Txn t) {
        Map<Id, Long> out = new TreeMap<>();
        try (RowCursor c = t.scan("account")) {
            while (c.next()) {
                out.put(c.id(), (Long) c.row().get(0));
            }
        }
        return out;
    }

}
