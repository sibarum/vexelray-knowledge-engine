package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.runtime.SequencerDaemon;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan §1 item 4 and R-6: a lone synchronous commit on daemons within 1 ms of the same commit on
 * {@code LocalDriver} (median over 1,000), and a commit storm's throughput within 10%. Both hosts run the engine's
 * default settings on a real directory, so each commit forces the log. The numbers are printed for the plan, which
 * records them with the sequencer's frame they chose.
 */
final class CommitLatencyTest {

    static final int LONE = 1_000;          // per round
    static final int WARM = 200;
    static final int STORM_THREADS = 16;
    static final int STORM_EACH = 200;

    @TempDir
    Path dir;

    /** Commit latencies in nanoseconds, after a warm-up: one row per transaction, one at a time. */
    static long[] lone(Engine e) {
        long[] took = new long[LONE];
        for (int i = -WARM; i < LONE; i++) {
            Txn t = e.begin(TxnOptions.snapshot());
            t.insert("item", Row.of("lone " + i, i));
            long start = System.nanoTime();
            assertTrue(t.commit(CommitOptions.none()).committed());
            long end = System.nanoTime();
            t.close();
            if (i >= 0) {
                took[i] = end - start;
            }
        }
        Arrays.sort(took);
        return took;
    }

    /** Commits a second from {@link #STORM_THREADS} threads committing one row each, as fast as they can. */
    static double storm(Engine e) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int k = 0; k < STORM_THREADS; k++) {
            int thread = k;
            threads.add(Thread.ofPlatform().start(() -> {
                try {
                    go.await();
                    for (int i = 0; i < STORM_EACH; i++) {
                        Txn t = e.begin(TxnOptions.snapshot());
                        t.insert("item", Row.of("storm " + thread + "/" + i, i));
                        if (!t.commit(CommitOptions.none()).committed()) {
                            throw new AssertionError("a storm commit aborted");
                        }
                        t.close();
                    }
                } catch (Throwable x) {
                    failed.compareAndSet(null, x);
                }
            }));
        }
        long start = System.nanoTime();
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
        long took = System.nanoTime() - start;
        if (failed.get() != null) {
            throw new AssertionError("the storm failed", failed.get());
        }
        return STORM_THREADS * STORM_EACH / (took / 1e9);
    }

    record Numbers(long median, long p99, double storm) {
        @Override
        public String toString() {
            return String.format("median %.3f ms, p99 %.3f ms, storm %.0f commits/s", median / 1e6, p99 / 1e6, storm);
        }
    }

    static final int ROUNDS = 3;

    /**
     * Both hosts open at once, measured in alternating rounds, so a stall of the disk's {@code force}, which both share,
     * lands on both and not on whichever ran second. A lone commit's latencies are pooled over the rounds; a storm's
     * throughput is its best round, since a stall only ever slows one down.
     */
    static Numbers[] measure(Engine... engines) throws InterruptedException {
        List<List<Long>> lone = new ArrayList<>();
        double[] storm = new double[engines.length];
        for (Engine e : engines) {
            assertTrue(e.ddl(Ddl.createTable(StepDaemonsTest.ITEM)).committed());
            storm(e);                               // warms the storm's paths
            lone.add(new ArrayList<>());
        }
        for (int round = 0; round < ROUNDS; round++) {
            for (int k = 0; k < engines.length; k++) {
                for (long took : lone(engines[k])) {
                    lone.get(k).add(took);
                }
                storm[k] = Math.max(storm[k], storm(engines[k]));
            }
        }
        Numbers[] out = new Numbers[engines.length];
        for (int k = 0; k < engines.length; k++) {
            long[] all = lone.get(k).stream().mapToLong(Long::longValue).sorted().toArray();
            out[k] = new Numbers(all[all.length / 2], all[all.length * 99 / 100], storm[k]);
        }
        return out;
    }

    @Test
    void aLoneCommitAndAStormOnDaemonsKeepUpWithLocalDriver() throws Exception {
        Numbers[] n;
        try (ShardEngine local = ShardEngine.open(dir.resolve("local"), ShardSettings.defaults(), new LocalDriver());
             Hosted daemons = new Hosted(dir.resolve("daemons"))) {
            n = measure(local, daemons.engine());
        }
        String report = "LocalDriver: " + n[0] + "; daemons (sequencer frame " + SequencerDaemon.FRAME + "): " + n[1];
        System.out.println("[latency] " + report);
        assertTrue(n[1].median() - n[0].median() <= 1_000_000L, "a lone commit within 1 ms: " + report);
        assertTrue(n[1].storm() >= 0.9 * n[0].storm(), "a storm within 10%: " + report);
    }
}
