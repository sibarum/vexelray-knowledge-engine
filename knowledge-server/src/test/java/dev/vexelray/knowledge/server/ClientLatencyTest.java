package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan §1 item 6, over in-VM (W2) and loopback TCP (W3): a lone synchronous commit and a point read through
 * the client, against the same on the engine in its own runtime. Both hosts run the default settings on a real directory, so a commit forces
 * the log; all are open at once and measured in alternating rounds, as slice R's {@code CommitLatencyTest} is, so a
 * stall of the disk lands on both.
 *
 * <p>C-16, ruled 2026-12-17: each median through the client within twice the worst one measured (plan §10, W2 and
 * W3). A point read: {@link #READ_VM} over in-VM and {@link #READ_TCP} over TCP. A lone commit: {@link #COMMIT_VM}
 * and {@link #COMMIT_TCP}. The engine in its own runtime is slice R's to bound. Each bound is a system property, in
 * nanoseconds, for a slower machine.
 */
final class ClientLatencyTest {

    static final int EACH = Integer.getInteger("knowledge.latency.each", 1_000);         // per round
    static final int WARM = Integer.getInteger("knowledge.latency.warm", 200);
    static final int ROUNDS = Integer.getInteger("knowledge.latency.rounds", 3);

    /** C-16's bounds on the medians, in nanoseconds: twice the worst measured, 0.071, 0.077, 1.74 and 1.73 ms. */
    static final long READ_VM = Long.getLong("knowledge.latency.read.vm", 142_000);
    static final long READ_TCP = Long.getLong("knowledge.latency.read.tcp", 154_000);
    static final long COMMIT_VM = Long.getLong("knowledge.latency.commit.vm", 3_480_000);
    static final long COMMIT_TCP = Long.getLong("knowledge.latency.commit.tcp", 3_460_000);

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    @TempDir
    Path dir;

    /** Lone commits' latencies, in nanoseconds: one row per transaction, one at a time. */
    static long[] commits(Engine e) {
        long[] took = new long[EACH];
        for (int i = -WARM; i < EACH; i++) {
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
        return took;
    }

    /** Point reads' latencies, in nanoseconds: one row by its ID, in a transaction held open. */
    static long[] reads(Engine e, List<Id> ids) {
        long[] took = new long[EACH];
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = -WARM; i < EACH; i++) {
                Id id = ids.get(Math.floorMod(i, ids.size()));
                long start = System.nanoTime();
                boolean found = t.get("item", id).isPresent();
                long end = System.nanoTime();
                assertTrue(found);
                if (i >= 0) {
                    took[i] = end - start;
                }
            }
        }
        return took;
    }

    static List<Id> fill(Engine e) {
        List<Id> ids = new ArrayList<>();
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = 0; i < 500; i++) {
                ids.add(t.insert("item", Row.of("read " + i, i)));
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        return ids;
    }

    record Numbers(long[] commits, long[] reads) {

        static long at(long[] sorted, int percent) {
            return sorted[sorted.length * percent / 100];
        }

        long commitMedian() {
            long[] c = commits.clone();
            java.util.Arrays.sort(c);
            return at(c, 50);
        }

        long readMedian() {
            long[] r = reads.clone();
            java.util.Arrays.sort(r);
            return at(r, 50);
        }

        String show() {
            long[] c = commits.clone();
            long[] r = reads.clone();
            java.util.Arrays.sort(c);
            java.util.Arrays.sort(r);
            return String.format("commit median %.3f ms, p99 %.3f ms; read median %.3f ms, p99 %.3f ms",
                    at(c, 50) / 1e6, at(c, 99) / 1e6, at(r, 50) / 1e6, at(r, 99) / 1e6);
        }
    }

    static Numbers measure(List<long[]> commits, List<long[]> reads) {
        return new Numbers(commits.stream().flatMapToLong(java.util.Arrays::stream).toArray(),
                reads.stream().flatMapToLong(java.util.Arrays::stream).toArray());
    }

    @Test
    void aLoneCommitAndAPointReadThroughTheClientOverInVmAndTcp() throws Exception {
        Path daemons = Files.createDirectories(dir.resolve("daemons"));
        Path client = Files.createDirectories(dir.resolve("client"));
        Path tcp = Files.createDirectories(dir.resolve("tcp"));
        String at = ClientHost.address("tcp");
        List<long[]> dc = new ArrayList<>();
        List<long[]> dr = new ArrayList<>();
        List<long[]> cc = new ArrayList<>();
        List<long[]> cr = new ArrayList<>();
        List<long[]> tc = new ArrayList<>();
        List<long[]> tr = new ArrayList<>();
        try (Engine d = new DaemonHost().open(new DirectoryFileIO(daemons), ShardSettings.defaults());
             Engine c = new ClientHost().open(new DirectoryFileIO(client), ShardSettings.defaults());
             Engine t = ClientHost.open(new DirectoryFileIO(tcp), ShardSettings.defaults(), at, at).engine()) {
            assertTrue(d.ddl(Ddl.createTable(ITEM)).committed());
            assertTrue(c.ddl(Ddl.createTable(ITEM)).committed());
            assertTrue(t.ddl(Ddl.createTable(ITEM)).committed());
            List<Id> dIds = fill(d);
            List<Id> cIds = fill(c);
            List<Id> tIds = fill(t);
            for (int round = 0; round < ROUNDS; round++) {
                dc.add(commits(d));
                cc.add(commits(c));
                tc.add(commits(t));
                dr.add(reads(d, dIds));
                cr.add(reads(c, cIds));
                tr.add(reads(t, tIds));
            }
        }
        Numbers vm = measure(cc, cr);
        Numbers overTcp = measure(tc, tr);
        String report = "in its own runtime: " + measure(dc, dr).show() + "; through the client over in-VM: "
                + vm.show() + "; through the client over loopback TCP: " + overTcp.show();
        System.out.println("[latency] " + report);
        assertTrue(vm.readMedian() <= READ_VM, "a read over in-VM within " + READ_VM / 1e6 + " ms: " + report);
        assertTrue(overTcp.readMedian() <= READ_TCP, "a read over TCP within " + READ_TCP / 1e6 + " ms: " + report);
        assertTrue(vm.commitMedian() <= COMMIT_VM, "a commit over in-VM within " + COMMIT_VM / 1e6 + " ms: " + report);
        assertTrue(overTcp.commitMedian() <= COMMIT_TCP,
                "a commit over TCP within " + COMMIT_TCP / 1e6 + " ms: " + report);
    }
}
