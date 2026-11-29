package dev.vexelray.knowledge.acceptance;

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
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The acceptance workload (slice 1 plan §8.4), grown with the slice: create a table, write rows in transactions,
 * restart, read them back and check every one, then scan them by a secondary index. Small segments and memtables, so the run rolls the log, flushes and
 * compacts. Run as a JVM program and as a native binary built with empty reachability config.
 *
 * <p>Usage: {@code knowledge-workload <empty directory>}. Prints {@code ok <rows>} and exits 0, or prints the failure
 * and exits 1. S7 adds the kill test: the binary killed mid-workload and checked on restart.
 */
public final class Workload {

    /** Rows the run writes. */
    static final int RECORDS = 1000;

    static final TableDef THING = TableDef.builder("thing")
            .column("name", ColumnType.TEXT).notNull()
            .column("weight", ColumnType.FLOAT8)
            .column("seen", ColumnType.TIMESTAMP)
            .column("blob", ColumnType.BYTES)
            .index("thing_name", "name")
            .build();

    static final ShardSettings SETTINGS = ShardSettings.defaults()
            .with(new StoreConfig(new LogConfig(16 << 10, 1 << 20), 32 << 10, 2048, 3, 2.0, 6));

    private Workload() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: knowledge-workload <directory>");
            System.exit(2);
        }
        try {
            int read = run(Path.of(args[0]));
            System.out.println("ok " + read);
        } catch (IOException | RuntimeException e) {
            System.out.println("failed: " + e);
            System.exit(1);
        }
    }

    /** Runs the workload in {@code dir} and answers how many rows it read back intact after the restart. */
    static int run(Path dir) throws IOException {
        Map<Id, Integer> written = new ConcurrentSkipListMap<>();
        try (ShardEngine engine = ShardEngine.open(dir, SETTINGS, new LocalDriver())) {
            check(engine.ddl(Ddl.createTable(THING)));
            for (int i = 0; i < RECORDS; ) {
                try (Txn t = engine.begin(TxnOptions.snapshot())) {
                    Map<Id, Integer> batch = new ConcurrentSkipListMap<>();
                    for (int k = 0; k < 10; k++, i++) {
                        batch.put(t.insert("thing", row(i)), i);
                    }
                    check(t.commit(CommitOptions.none()));
                    written.putAll(batch);
                }
            }
        }
        int read = 0;
        try (ShardEngine engine = ShardEngine.open(dir, SETTINGS, new LocalDriver());
             Txn t = engine.begin(TxnOptions.snapshot());
             RowCursor c = t.scan("thing")) {
            while (c.next()) {
                Integer i = written.get(c.id());
                if (i == null || !c.row().equals(row(i))) {
                    throw new IllegalStateException("row " + c.id() + " came back as " + c.row());
                }
                read++;
            }
        }
        if (read != RECORDS) {
            throw new IllegalStateException("read " + read + " of " + RECORDS);
        }
        int prefixed = 0;
        try (ShardEngine engine = ShardEngine.open(dir, SETTINGS, new LocalDriver());
             Txn t = engine.begin(TxnOptions.snapshot());
             RowCursor c = t.scanIndex("thing_name", KeyRange.prefix("thing-1"))) {
            while (c.next()) {
                if (!((String) c.row().get(0)).startsWith("thing-1")) {
                    throw new IllegalStateException("the index returned " + c.row());
                }
                prefixed++;
            }
        }
        if (prefixed != 111) {                     // thing-1, thing-10 to 19, thing-100 to 199
            throw new IllegalStateException("the index found " + prefixed + " names starting thing-1, not 111");
        }
        return read;
    }

    static Row row(int i) {
        return Row.of("thing-" + i + (i % 3 == 0 ? "\0é😀" : ""), i * 0.5,
                Instant.ofEpochSecond(1_700_000_000L + i, 1000L * i), new byte[] {(byte) i, 0, (byte) 0xFF});
    }

    private static void check(Outcome o) {
        if (!o.committed()) {
            throw new IllegalStateException("did not commit: " + o);
        }
    }
}
