package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.SequencerConfig;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan §1 item 3: while 16 writers update a table without pause, priority transactions claim rows of it, stay
 * open for more than 3 × X and commit. Every write to a claimed row in that time is refused, writes to others go on,
 * and the history has no anomaly. {@code -Dknowledge.priority.rounds} sets how many, 3 by default.
 */
final class PriorityHistoryTest {

    static final long X = 400_000;

    @Test
    void aPriorityTransactionOutlivesTheDeadlineAmongSixteenWriters() throws Exception {
        int rounds = Integer.getInteger("knowledge.priority.rounds", 3);
        SequencerConfig d = SequencerConfig.DEFAULT;
        var settings = EngineTest.SETTINGS.with(new SequencerConfig(X, d.idempotencyMicros(), d.rankClampMicros(),
                d.maxBatch(), d.cacheCapacity()));
        LocalDriver driver = new LocalDriver();
        try (ShardEngine e = ShardEngine.open(new FaultyFileIO(), settings, driver)) {
            e.ddl(Ddl.createTable(HistoryTest.REG));
            List<Id> regs = new ArrayList<>();
            Map<Id, Long> initial = new HashMap<>();
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int i = 0; i < 64; i++) {
                    Id id = t.insert("reg", Row.of((long) -i - 1));
                    regs.add(id);
                    initial.put(id, (long) -i - 1);
                }
                assertTrue(t.commit(CommitOptions.none()).committed());
            }
            History history = new History(initial);
            AtomicLong values = new AtomicLong();
            AtomicInteger refused = new AtomicInteger();
            ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
            boolean[] stop = new boolean[1];
            List<Thread> threads = new ArrayList<>();
            for (int w = 0; w < 16; w++) {
                Random r = new Random(w);
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        while (true) {
                            synchronized (stop) {
                                if (stop[0]) {
                                    return;
                                }
                            }
                            write(e, r, regs, values, history, refused);
                            Thread.sleep(3);        // the checkers compare every two commits
                        }
                    } catch (Throwable x) {
                        errors.add(x);
                    }
                }));
            }
            for (int round = 0; round < rounds && errors.isEmpty(); round++) {
                List<Id> mine = regs.subList(round * 8, round * 8 + 8);
                int before = refused.get();
                int others = history.committedCount();
                long began = System.nanoTime();
                try (Txn p = e.begin(TxnOptions.snapshot().withPriority(Claim.rows("reg", mine)))) {
                    Map<Id, Long> reads = new HashMap<>();
                    Map<Id, Long> writes = new HashMap<>();
                    for (Id id : mine) {
                        reads.put(id, (Long) p.get("reg", id).orElseThrow().get(0));
                        Thread.sleep(3 * X / 1000 / mine.size() + 20);
                        writes.put(id, values.incrementAndGet());
                        p.update("reg", id, Row.of(writes.get(id)));
                    }
                    assertTrue(System.nanoTime() - began > 3 * X * 1000, "open for more than 3 X");
                    Outcome o = p.commit(CommitOptions.none());
                    Timestamp at = assertCommitted(o);
                    history.committed(p.snapshot(), at, reads, writes);
                }
                assertTrue(refused.get() - before > 20, "claims refused " + (refused.get() - before));
                assertTrue(history.committedCount() - others > 100, "others went on");
            }
            synchronized (stop) {
                stop[0] = true;
            }
            for (Thread t : threads) {
                t.join();
            }
            assertTrue(errors.isEmpty(), errors.toString());
            // lostUpdates is what a write to a claimed row that got through would be: after the priority
            // transaction's snapshot, before its commit, on a row it wrote.
            assertEquals(List.of(), history.lostUpdates());
            assertEquals(List.of(), history.snapshotViolations());
            assertEquals(List.of(), history.orderViolations());
            System.out.println("[priority] " + rounds + " priority transactions of " + 3 * X / 1000 + " ms and more; "
                    + history.committedCount() + " commits, " + refused + " writes refused as claimed");
        }
        if (driver.failure() != null) {
            throw new AssertionError(driver.failure());
        }
    }

    static Timestamp assertCommitted(Outcome o) {
        assertTrue(o instanceof Outcome.Committed, "the priority transaction: " + o);
        return ((Outcome.Committed) o).commitTs();
    }

    private static void write(ShardEngine e, Random r, List<Id> regs, AtomicLong values, History history,
                              AtomicInteger refused) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Map<Id, Long> reads = new HashMap<>();
            Map<Id, Long> writes = new HashMap<>();
            for (int k = 0; k < 2; k++) {
                Id id = regs.get(r.nextInt(regs.size()));
                if (reads.containsKey(id)) {
                    continue;               // it would read its own write, which the checkers do not expect
                }
                reads.put(id, (Long) t.get("reg", id).orElseThrow().get(0));
                long v = values.incrementAndGet();
                try {
                    t.update("reg", id, Row.of(v));
                    writes.put(id, v);
                } catch (WriteRefused x) {
                    refused.incrementAndGet();      // and it goes on with what it could write
                    reads.remove(id);
                }
            }
            Outcome o = t.commit(CommitOptions.none());
            if (o instanceof Outcome.Committed(Timestamp ts) && !writes.isEmpty()) {
                history.committed(t.snapshot(), ts, reads, writes);
            } else {
                refused.addAndGet(o instanceof Outcome.Claimed ? 1 : 0);
                history.read(t.snapshot(), reads);
            }
        }
    }
}
