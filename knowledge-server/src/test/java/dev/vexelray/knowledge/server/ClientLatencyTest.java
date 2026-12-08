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
 * <p>C-16: measured before bounded. The numbers are printed for the plan, and the bounds are the author's, from
 * them; until then this test holds only that every commit commits and every read finds its row.
 */
final class ClientLatencyTest {

    static final int EACH = Integer.getInteger("knowledge.latency.each", 1_000);         // per round
    static final int WARM = Integer.getInteger("knowledge.latency.warm", 200);
    static final int ROUNDS = Integer.getInteger("knowledge.latency.rounds", 3);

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
        String report = "in its own runtime: " + measure(dc, dr).show() + "; through the client over in-VM: "
                + measure(cc, cr).show() + "; through the client over loopback TCP: " + measure(tc, tr).show();
        System.out.println("[latency] " + report);
    }
}
