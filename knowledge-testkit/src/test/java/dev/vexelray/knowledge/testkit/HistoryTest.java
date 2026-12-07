package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The anomaly suite (slice 1 plan §8.3) on recorded histories: concurrent transactions over registers, every read and
 * committed write recorded, checked afterwards by {@link History}. And write skew, the documented limit of
 * {@code SNAPSHOT}.
 */
final class HistoryTest {

    static final TableDef REG = TableDef.builder("reg").column("v", ColumnType.INT8).notNull().build();

    /**
     * Writers read some registers and write others, readers read; every read saw exactly what was committed at or
     * below its snapshot, and no update was lost.
     */
    @Test
    void recordedHistoriesAreSnapshotIsolated() throws Exception {
        for (long seed = 0; seed < 3; seed++) {
            LocalDriver driver = new LocalDriver();
            try (Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver)) {
                e.ddl(Ddl.createTable(REG));
                List<Id> regs = new ArrayList<>();
                Map<Id, Long> initial = new HashMap<>();
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    for (int i = 0; i < 8; i++) {
                        Id id = t.insert("reg", Row.of((long) -i - 1));
                        regs.add(id);
                        initial.put(id, (long) -i - 1);
                    }
                    t.commit(CommitOptions.none());
                }
                History history = new History(initial);
                AtomicLong values = new AtomicLong();
                ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
                List<Thread> threads = new ArrayList<>();
                for (int w = 0; w < 8; w++) {
                    long s = seed * 100 + w;
                    boolean writer = w < 5;
                    threads.add(Thread.ofPlatform().start(() -> {
                        Random r = new Random(s);
                        try {
                            for (int i = 0; i < 120; i++) {
                                try (Txn t = e.begin(TxnOptions.snapshot())) {
                                    Timestamp snapshot = t.snapshot();
                                    Map<Id, Long> reads = new HashMap<>();
                                    for (int k = 0; k < 1 + r.nextInt(4); k++) {
                                        Id id = regs.get(r.nextInt(regs.size()));
                                        reads.put(id, (Long) t.get("reg", id).map(row -> row.get(0)).orElse(null));
                                    }
                                    Map<Id, Long> writes = new HashMap<>();
                                    if (writer) {
                                        for (int k = 0; k < 1 + r.nextInt(2); k++) {
                                            Id id = regs.get(r.nextInt(regs.size()));
                                            long v = values.incrementAndGet();
                                            t.update("reg", id, Row.of(v));
                                            writes.put(id, v);
                                        }
                                    }
                                    Outcome o = t.commit(CommitOptions.none());
                                    if (o instanceof Outcome.Committed(Timestamp ts) && !writes.isEmpty()) {
                                        history.committed(snapshot, ts, reads, writes);
                                    } else {
                                        history.read(snapshot, reads);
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
                assertEquals(List.of(), history.snapshotViolations(), "seed " + seed);
                assertEquals(List.of(), history.lostUpdates(), "seed " + seed);
                assertEquals(List.of(), history.orderViolations(), "seed " + seed);
                assertTrue(history.committedCount() > 100, "committed " + history.committedCount());
            }
            if (driver.failure() != null) {
                throw new AssertionError(driver.failure());
            }
        }
    }

    /** The checker itself: it catches a read from after its snapshot, a missed write and a lost update. */
    @Test
    void theCheckerCatchesAnomalies() {
        Id a = Id.of(1, 16, 1, 1);
        History h = new History(Map.of(a, 0L));
        h.committed(Timestamp.ofMicros(10), Timestamp.ofMicros(20), Map.of(), Map.of(a, 1L));
        h.read(Timestamp.ofMicros(15), Map.of(a, 1L));                       // saw the future
        h.read(Timestamp.ofMicros(25), Map.of(a, 0L));                       // missed the past
        h.committed(Timestamp.ofMicros(12), Timestamp.ofMicros(30), Map.of(a, 0L), Map.of(a, 2L));   // lost update
        assertEquals(2, h.snapshotViolations().size(), h.snapshotViolations().toString());
        assertEquals(1, h.lostUpdates().size(), h.lostUpdates().toString());
    }

    static final TableDef DOCTOR = TableDef.builder("doctor").column("on_call", ColumnType.BOOL).notNull().build();

    /**
     * Write skew (slice 1 plan §8.3): two doctors are on call; each, in its own transaction, checks that the other is
     * still on call and goes off. Under {@code SNAPSHOT} both commit, since they write different rows, and nobody is
     * on call. This is the documented limit of the level; {@code SERIALIZABLE} (later) refuses one.
     */
    @Test
    void writeSkewIsPossibleUnderSnapshot() throws Exception {
        LocalDriver driver = new LocalDriver();
        try (Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver)) {
            e.ddl(Ddl.createTable(DOCTOR));
            Id alice;
            Id bob;
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                alice = t.insert("doctor", Row.of(true));
                bob = t.insert("doctor", Row.of(true));
                t.commit(CommitOptions.none());
            }
            try (Txn a = e.begin(TxnOptions.snapshot()); Txn b = e.begin(TxnOptions.snapshot())) {
                assertTrue(onCall(a, alice, bob) == 2 && onCall(b, alice, bob) == 2);
                a.update("doctor", alice, Row.of(false));
                b.update("doctor", bob, Row.of(false));
                assertTrue(a.commit(CommitOptions.none()).committed());
                assertTrue(b.commit(CommitOptions.none()).committed(), "both commit: write skew");
            }
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals(0, onCall(t, alice, bob), "and nobody is on call");
            }
        }
    }

    static int onCall(Txn t, Id... doctors) {
        int n = 0;
        for (Id d : doctors) {
            if ((Boolean) t.get("doctor", d).orElseThrow().get(0)) {
                n++;
            }
        }
        return n;
    }
}
