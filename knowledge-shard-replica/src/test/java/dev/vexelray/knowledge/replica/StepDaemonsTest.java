package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.txn.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan W2, §1 item 2: the shard's steps hosted by daemons in the shard-replica runtime. A workload runs on
 * wakes alone, an idle shard calls no step for ten seconds, the timer wakes the compactor and nothing else (R-7), and
 * a restart recovers what was committed.
 */
final class StepDaemonsTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    /** Small memtables and segments, so the workload flushes and compacts. */
    static final String[] SMALL = {"--knowledge.store.memtableBytes=16384", "--knowledge.store.blockBytes=1024",
            "--knowledge.store.compactionWidth=3", "--knowledge.store.sizeRatio=2", "--knowledge.store.maxSegments=6",
            "--knowledge.store.logSegmentBytes=8192"};

    /** No timer ticks inside a test's window. */
    static final String[] NO_TICKS = {"--knowledge.compact.every=1h", "--knowledge.vectors.every=1h"};

    @TempDir
    Path dir;

    static String[] with(String[] a, String... b) {
        String[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static void fill(Engine e, int from, int to) {
        for (int i = from; i < to; i += 50) {
            Txn t = e.begin(TxnOptions.snapshot());
            for (int j = i; j < Math.min(to, i + 50); j++) {
                t.insert("item", Row.of("an item with a name long enough to fill memtables, number " + j, j % 13));
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
            t.close();
        }
    }

    static int count(Engine e, String index) {
        Txn t = e.begin(TxnOptions.snapshot());
        int n = 0;
        try (RowCursor c = index == null ? t.scan("item") : t.scanIndex(index, KeyRange.all())) {
            while (c.next()) {
                n++;
            }
        }
        t.close();
        return n;
    }

    @Test
    void aWorkloadRunsOnWakesAndAnIdleShardCallsNoStep() throws Exception {
        String[] settings = with(SMALL, NO_TICKS);
        try (Hosted h = new Hosted(dir, settings)) {
            h.calls().forEach((step, calls) -> assertTrue(calls >= 1,
                    step + " is called once as its daemon starts, for what recovery left: the shard's own wakes came"
                            + " before any mailbox"));
            Engine e = h.engine();
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            fill(e, 0, 1500);
            assertTrue(e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))).committed());
            fill(e, 1500, 2000);
            assertEquals(2000, count(e, null));
            assertEquals(2000, count(e, "item_n"), "the online build backfilled on its daemon");

            Map<String, Long> quiet = h.awaitQuiet(500, 60_000);
            for (String step : List.of(Step.SEQUENCER, Step.FLUSHER, Step.COMPACTOR, Step.BUILDER)) {
                assertTrue(quiet.get(step) > 1, step + " was called beyond its start: " + quiet);
            }
            Thread.sleep(10_000);
            assertEquals(quiet, h.calls(), "ten idle seconds call no step");
            assertEquals(0, h.stop(), "an orderly close");
        }
        try (Hosted h = new Hosted(dir, settings)) {
            assertEquals(2000, count(h.engine(), null), "recovered after a restart");
            assertEquals(2000, count(h.engine(), "item_n"));
            fill(h.engine(), 2000, 2050);
            assertEquals(2050, count(h.engine(), "item_n"));
        }
    }

    @Test
    void theTimerWakesTheCompactorAndNothingElse() throws Exception {
        try (Hosted h = new Hosted(dir, "--knowledge.compact.every=50ms", "--knowledge.vectors.every=1h")) {
            assertTrue(h.engine().ddl(Ddl.createTable(ITEM)).committed());
            Thread.sleep(300);
            Map<String, Long> before = h.calls();
            Thread.sleep(1_000);
            Map<String, Long> after = h.calls();
            assertTrue(after.get(Step.COMPACTOR) - before.get(Step.COMPACTOR) >= 5,
                    "ticks every 50 ms: " + before + " then " + after);
            for (String step : List.of(Step.SEQUENCER, Step.FLUSHER, Step.BUILDER, Step.VECTORS, Step.COVERAGE)) {
                assertEquals(before.get(step), after.get(step), step + " is not ticked");
            }
        }
    }
}
