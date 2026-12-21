package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Listening;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan §1 item 8 (A-21): what access control costs, measured. A role granted two tables of 10,000 rows, one with
 * row security on and a one-comparison policy that every row passes, reads a row by its ID and scans the table, in
 * process and through the client over in-VM; and a login over loopback TCP, by a password at the default count and at
 * the least one. Measured in alternating rounds, as {@link ClientLatencyTest} is.
 *
 * <p>A-21, as the author ruled it (2026-12-21): a policy costs at most {@link #BOUND} times its absence, for a point
 * read and a scan, in process and through the client, by the medians. Ratios, not times, so it holds on any machine.
 * The login is printed, not bounded: the client's PBKDF2 at 600,000 iterations is the machine's speed.
 * {@code knowledge.latency.*} sizes it, and {@code knowledge.latency.bound} loosens the ratio on a noisy machine.
 */
final class AccessLatencyTest {

    static final int ROWS = 10_000;
    static final int READS = Integer.getInteger("knowledge.latency.each", 1_000);
    static final int BATCH = 20;
    static final int SCANS = Integer.getInteger("knowledge.latency.scans", 20);
    static final int LOGINS = Integer.getInteger("knowledge.latency.logins", 10);
    static final int ROUNDS = Integer.getInteger("knowledge.latency.rounds", 3);
    static final double BOUND = Double.parseDouble(System.getProperty("knowledge.latency.bound", "1.5"));

    static final String ROLE = "reader";

    @TempDir
    Path dir;

    static TableDef table(String name) {
        return TableDef.builder(name).column("name", ColumnType.TEXT).notNull().column("n", ColumnType.INT4).build();
    }

    /** Makes both tables, fills them, and grants them to {@link #ROLE}, {@code guarded} under its policy. */
    static List<List<Id>> setUp(Engine owner) {
        assertTrue(owner.ddl(Ddl.createTable(table("plain"))).committed());
        assertTrue(owner.ddl(Ddl.createTable(table("guarded"))).committed());
        List<Id> plain = new ArrayList<>();
        List<Id> guarded = new ArrayList<>();
        for (int from = 0; from < ROWS; from += 1_000) {
            try (Txn t = owner.begin(TxnOptions.snapshot())) {
                for (int i = from; i < from + 1_000; i++) {
                    plain.add(t.insert("plain", Row.of("row " + i, i)));
                    guarded.add(t.insert("guarded", Row.of("row " + i, i)));
                }
                assertTrue(t.commit(CommitOptions.none()).committed());
            }
        }
        ok(owner, new SecurityChange.CreateRole(Role.user(ROLE)));
        ok(owner, new SecurityChange.AddGrant(Grant.on(ROLE, Action.SELECT, "plain")));
        ok(owner, new SecurityChange.AddGrant(Grant.on(ROLE, Action.SELECT, "guarded")));
        ok(owner, new SecurityChange.SetRowSecurity("guarded", true));
        ok(owner, new SecurityChange.CreatePolicy(Policy.of("guarded", "all", Action.SELECT, "(>= n 0)", null)));
        return List.of(plain, guarded);
    }

    static void ok(Engine owner, SecurityChange change) {
        assertTrue(owner.security().change(change).committed(), change.toString());
    }

    /**
     * Point reads' latencies, in nanoseconds a read, of rows by ID in {@code table}, in a transaction held open. Each
     * sample times {@link #BATCH} reads, since one read in process is near the timer's resolution.
     */
    static long[] reads(Engine e, String table, List<Id> ids) {
        int samples = Math.max(1, READS / BATCH);
        long[] took = new long[samples];
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            int k = 0;
            for (int s = -Math.max(1, samples / 5); s < samples; s++) {
                long start = System.nanoTime();
                for (int b = 0; b < BATCH; b++, k++) {
                    Id id = ids.get(Math.floorMod(k * 7919, ids.size()));
                    assertTrue(t.get(table, id).isPresent(), table + " " + id);
                }
                long end = System.nanoTime();
                if (s >= 0) {
                    took[s] = (end - start) / BATCH;
                }
            }
        }
        return took;
    }

    /** Whole scans' latencies, in nanoseconds: every row of {@code table}, each in a transaction of its own. */
    static long[] scans(Engine e, String table) {
        long[] took = new long[SCANS];
        for (int i = -2; i < SCANS; i++) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                long start = System.nanoTime();
                int rows = 0;
                try (RowCursor c = t.scan(table)) {
                    while (c.next()) {
                        rows++;
                    }
                }
                long end = System.nanoTime();
                assertEquals(ROWS, rows, table);
                if (i >= 0) {
                    took[i] = end - start;
                }
            }
        }
        return took;
    }

    /** The four series of one engine: reads and scans, without and with the policy. */
    static final class Series {
        final List<long[]> plainReads = new ArrayList<>();
        final List<long[]> guardedReads = new ArrayList<>();
        final List<long[]> plainScans = new ArrayList<>();
        final List<long[]> guardedScans = new ArrayList<>();

        void round(Engine e, List<List<Id>> ids) {
            plainReads.add(reads(e, "plain", ids.get(0)));
            guardedReads.add(reads(e, "guarded", ids.get(1)));
            plainScans.add(scans(e, "plain"));
            guardedScans.add(scans(e, "guarded"));
        }

        /** A-21's bound: under the policy, a read and a scan take at most {@link #BOUND} times as long. */
        void bounded(String where) {
            within(where + ", a point read", median(plainReads), median(guardedReads));
            within(where + ", a scan", median(plainScans), median(guardedScans));
        }

        String show() {
            return String.format("read %s, under the policy %s; scan %s, under the policy %s",
                    ms(median(plainReads)), ms(median(guardedReads)), ms(median(plainScans)),
                    ms(median(guardedScans)));
        }
    }

    static void within(String what, long without, long with) {
        assertTrue(with <= BOUND * without, String.format("%s under the policy took %s against %s without: over %.2f times",
                what, ms(with), ms(without), BOUND));
    }

    static long median(List<long[]> series) {
        long[] all = series.stream().flatMapToLong(Arrays::stream).toArray();
        Arrays.sort(all);
        return all[all.length / 2];
    }

    static String ms(long nanos) {
        return String.format("%.3f ms", nanos / 1e6);
    }

    @Test
    void readsAndScansWithAndWithoutAPolicyInProcessAndThroughTheClient() throws Exception {
        Path daemons = Files.createDirectories(dir.resolve("daemons"));
        Path client = Files.createDirectories(dir.resolve("client"));
        Series inProcess = new Series();
        Series overVm = new Series();
        try (ShardEngine d = new DaemonHost().open(new DirectoryFileIO(daemons), ShardSettings.defaults());
             Engine c = new ClientHost().open(new DirectoryFileIO(client), ShardSettings.defaults())) {
            List<List<Id>> dIds = setUp(d);
            List<List<Id>> cIds = setUp(c);
            Engine dRole = d.as(ROLE);
            Engine cRole = new ClientHost().as(c, ROLE);
            for (int round = 0; round < ROUNDS; round++) {
                inProcess.round(dRole, dIds);
                overVm.round(cRole, cIds);
            }
        }
        System.out.println("[latency] as a granted role, of " + ROWS + " rows, in process: " + inProcess.show()
                + "; through the client over in-VM: " + overVm.show());
        inProcess.bounded("in process");
        overVm.bounded("through the client");
    }

    @Test
    void aLoginOverLoopbackTcp() throws Exception {
        String at = ClientHost.address("tcp");
        ClientHost.Linked admin = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try {
            at = admin.serverRuntime().await(Listening.TOPIC, 1, Duration.ofSeconds(30)).getLast().address();
            SecretEntropy entropy = SecretEntropy.seeded(29);
            ok(admin.engine(), new SecurityChange.CreateRole(Role.user("slow")));
            ok(admin.engine(), new SecurityChange.CreateRole(Role.user("quick")));
            ok(admin.engine(), new SecurityChange.SetPassword("slow",
                    Passwords.verifier("slow".toCharArray(), entropy, Passwords.ITERATIONS)));
            ok(admin.engine(), new SecurityChange.SetPassword("quick",
                    Passwords.verifier("quick".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
            List<long[]> slow = new ArrayList<>();
            List<long[]> quick = new ArrayList<>();
            for (int round = 0; round < ROUNDS; round++) {
                slow.add(logins(at, "slow"));
                quick.add(logins(at, "quick"));
            }
            System.out.println("[latency] a login over loopback TCP, from the client runtime's start to the first "
                    + "transaction: at " + Passwords.ITERATIONS + " iterations " + ms(median(slow)) + ", at "
                    + Passwords.MIN_ITERATIONS + " " + ms(median(quick)));
        } finally {
            admin.engine().close();
        }
    }

    /** Logins' latencies: a client runtime started, logged in, and its first transaction begun. */
    static long[] logins(String at, String role) {
        long[] took = new long[LOGINS];
        for (int i = -1; i < LOGINS; i++) {
            long start = System.nanoTime();
            ClientRuntimeWiring wiring = new ClientRuntimeWiring();
            Runtimes.Running client = Runtimes.of(wiring).launch("--connect.server.address=" + at);
            assertTrue(client.started());
            try (ClientEngine e = ClientEngine.over(wiring, client::stop,
                    Credentials.password(role, role.toCharArray()));
                 Txn t = e.begin(TxnOptions.snapshot())) {
                long end = System.nanoTime();
                assertTrue(t != null);
                if (i >= 0) {
                    took[i] = end - start;
                }
            }
        }
        return took;
    }
}
