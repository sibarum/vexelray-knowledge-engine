package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan §1 item 6, the stream (W4): {@link #COMMITS} micro-commits of one row each, from one session through the
 * client, over in-VM and over loopback TCP, against the same commits from {@link #THREADS} threads in process, each a
 * transaction of one insert. For reference, the same micro-commits from a stream in process too. Every host runs the
 * default settings on a real directory, so a commit forces the log; all are open at once and measured in alternating
 * rounds, as {@link ClientLatencyTest} is.
 *
 * <p>C-16, ruled 2026-12-17: every round of a stream through the client at least half the slowest one measured (plan
 * §10, W4): {@link #STREAM_VM} commits/s over in-VM and {@link #STREAM_TCP} over TCP. Each is a system property, for a
 * slower machine.
 */
final class StreamThroughputTest {

    static final int COMMITS = Integer.getInteger("knowledge.stream.commits", 10_000);
    static final int THREADS = 16;
    static final int ROUNDS = Integer.getInteger("knowledge.stream.rounds", 3);

    /** C-16's bounds, in commits/s: half the slowest round measured, 9,200 and 10,400. */
    static final int STREAM_VM = Integer.getInteger("knowledge.stream.vm", 4_600);
    static final int STREAM_TCP = Integer.getInteger("knowledge.stream.tcp", 5_200);

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    @TempDir
    Path dir;

    /** {@link #COMMITS} micro-commits from one stream, waited for together; the seconds they took. */
    static double stream(Engine e, int round) {
        long start = System.nanoTime();
        List<CompletableFuture<Outcome>> outcomes = new ArrayList<>(COMMITS);
        try (CommitStream s = e.stream()) {
            for (int i = 0; i < COMMITS; i++) {
                outcomes.add(s.send(List.of(Write.put("item", s.newId("item"), Row.of("s" + round + "-" + i, i)))));
            }
        }
        for (CompletableFuture<Outcome> o : outcomes) {
            assertTrue(o.join().committed());
        }
        return (System.nanoTime() - start) / 1e9;
    }

    /** {@link #COMMITS} transactions of one insert each, from {@link #THREADS} threads; the seconds they took. */
    static double threads(Engine e, int round) throws InterruptedException {
        AtomicInteger next = new AtomicInteger();
        AtomicInteger committed = new AtomicInteger();
        long start = System.nanoTime();
        List<Thread> threads = new ArrayList<>();
        for (int k = 0; k < THREADS; k++) {
            threads.add(Thread.ofPlatform().start(() -> {
                for (int i; (i = next.getAndIncrement()) < COMMITS; ) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        t.insert("item", Row.of("t" + round + "-" + i, i));
                        if (t.commit(CommitOptions.none()).committed()) {
                            committed.incrementAndGet();
                        }
                    }
                }
            }));
        }
        for (Thread t : threads) {
            t.join();
        }
        double took = (System.nanoTime() - start) / 1e9;
        assertEquals(COMMITS, committed.get());
        return took;
    }

    static String show(List<Double> seconds) {
        double best = seconds.stream().mapToDouble(Double::doubleValue).min().orElseThrow();
        double worst = seconds.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
        return String.format("%,.0f to %,.0f commits/s (%.2f to %.2f s)", COMMITS / worst, COMMITS / best, best,
                worst);
    }

    @Test
    void aStreamOfMicroCommitsAgainstSixteenThreadsInProcess() throws Exception {
        Path daemons = Files.createDirectories(dir.resolve("daemons"));
        Path client = Files.createDirectories(dir.resolve("client"));
        Path tcp = Files.createDirectories(dir.resolve("tcp"));
        String at = ClientHost.address("tcp");
        List<Double> inThreads = new ArrayList<>();
        List<Double> inStream = new ArrayList<>();
        List<Double> overVm = new ArrayList<>();
        List<Double> overTcp = new ArrayList<>();
        try (Engine d = new DaemonHost().open(new DirectoryFileIO(daemons), ShardSettings.defaults());
             Engine c = new ClientHost().open(new DirectoryFileIO(client), ShardSettings.defaults());
             Engine t = ClientHost.open(new DirectoryFileIO(tcp), ShardSettings.defaults(), at, at).engine()) {
            for (Engine e : List.of(d, c, t)) {
                assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
                stream(e, -1);                  // warm
            }
            threads(d, -1);
            for (int round = 0; round < ROUNDS; round++) {
                inThreads.add(threads(d, round));
                inStream.add(stream(d, round));
                overVm.add(stream(c, round));
                overTcp.add(stream(t, round));
            }
        }
        System.out.println("[stream] " + COMMITS + " commits of one row: " + THREADS + " threads in process "
                + show(inThreads) + "; a stream in process " + show(inStream) + "; a stream through the client over"
                + " in-VM " + show(overVm) + "; over loopback TCP " + show(overTcp));
        double slowestVm = COMMITS / overVm.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
        double slowestTcp = COMMITS / overTcp.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
        assertTrue(slowestVm >= STREAM_VM, "a stream over in-VM at " + STREAM_VM + " commits/s or more: "
                + show(overVm));
        assertTrue(slowestTcp >= STREAM_TCP, "a stream over TCP at " + STREAM_TCP + " commits/s or more: "
                + show(overTcp));
    }
}
