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
 * The acceptance workload (slice 1 plan §8.4, slice 2 plan §1.2, slice 3 plan §1.2), grown with each slice: create a
 * table, write rows in transactions, restart, read them back and check every one, then scan them by a secondary index;
 * then the entity workload ({@link EntityWorkload}): generated entity types with a hierarchy, an extension and
 * references with each delete rule, queried with joins and aggregates across restarts; and its graph half
 * ({@link GraphWorkload}): edge entities, co-located and not, traversed by hops and reach; and its vector half
 * ({@link VectorWorkload}): two embedding versions of the products, searched in every mode, by graph and flat, filtered
 * and from a traversal, across a re-embedding, deletes and restarts. The kill test's writer adds an order, an edge and
 * an embedded product to every batch. Small segments and memtables, so the run rolls the log, flushes and compacts.
 * Run as a JVM program and as a native binary built with empty reachability config.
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

    /**
     * {@code knowledge-workload <dir>}: the whole run. {@code knowledge-workload write <dir>}: commit batches until
     * killed, printing {@code acked <n>} after each. {@code knowledge-workload verify <dir>}: check what a killed writer
     * left, printing {@code ok <rows>}.
     */
    public static void main(String[] args) {
        try {
            if (args.length == 1) {
                System.out.println("ok " + run(Path.of(args[0])));
            } else if (args.length == 2 && args[0].equals("write")) {
                write(Path.of(args[1]));
            } else if (args.length == 2 && args[0].equals("verify")) {
                System.out.println("ok " + verify(Path.of(args[1])));
            } else {
                System.err.println("usage: knowledge-workload [write | verify] <directory>");
                System.exit(2);
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("failed: " + e);
            System.exit(1);
        }
    }

    // ---- the kill test's halves (slice 1 plan §8.4) ----

    /** Rows numbered 0, 1, 2, ..., each number unique. */
    static final TableDef SEQ = TableDef.builder("seq")
            .column("n", ColumnType.INT8).notNull()
            .uniqueIndex("seq_n", "n")
            .build();

    /** Rows per commit. */
    static final int BATCH = 5;

    /**
     * Commits batches of {@link #BATCH} rows numbered on from what is there, forever, printing {@code acked <n>} once
     * the commit holding row {@code n} is durable. Killing it at any moment must leave every acknowledged row, and no
     * part of a commit.
     */
    static void write(Path dir) throws IOException {
        try (ShardEngine engine = ShardEngine.open(dir, SETTINGS, new LocalDriver())) {
            if (engine.table("seq").isEmpty()) {
                check(engine.ddl(Ddl.createTable(SEQ)));
            }
            long next = count(engine);
            @SuppressWarnings("unchecked") dev.vexelray.knowledge.api.entity.Ref<dev.vexelray.knowledge.acceptance.model.Product>[]
                    product = new dev.vexelray.knowledge.api.entity.Ref[1];
            var customer = EntityWorkload.ensure(engine, product);
            while (true) {
                try (Txn t = engine.begin(TxnOptions.snapshot())) {
                    for (int k = 0; k < BATCH; k++) {
                        t.insert("seq", Row.of(next + k));
                    }
                    EntityWorkload.order(t, customer[0], product[0], next, BATCH);    // in the same commit
                    VectorWorkload.product(t, next);
                    check(t.commit(CommitOptions.none()));
                }
                next += BATCH;
                System.out.println("acked " + (next - 1));
                System.out.flush();
            }
        }
    }

    /**
     * What a killed writer left: the rows are numbered exactly 0 to k − 1, k a whole number of batches, and the unique
     * index holds each once. Answers k, which the caller checks covers every acknowledged row.
     */
    static long verify(Path dir) throws IOException {
        try (ShardEngine engine = ShardEngine.open(dir, SETTINGS, new LocalDriver())) {
            if (engine.table("seq").isEmpty()) {
                return 0;
            }
            java.util.TreeSet<Long> seen = new java.util.TreeSet<>();
            try (Txn t = engine.begin(TxnOptions.snapshot()); RowCursor c = t.scan("seq")) {
                while (c.next()) {
                    if (!seen.add((Long) c.row().get(0))) {
                        throw new IllegalStateException("row " + c.row() + " twice");
                    }
                }
            }
            long k = seen.size();
            if (k % BATCH != 0 || (k > 0 && (seen.first() != 0 || seen.last() != k - 1))) {
                throw new IllegalStateException("not a prefix of whole commits: " + k + " rows from " + seen.first()
                        + " to " + seen.last());
            }
            long indexed = 0;
            try (Txn t = engine.begin(TxnOptions.snapshot());
                 RowCursor c = t.scanIndex("seq_n", KeyRange.all())) {
                long expect = 0;
                while (c.next()) {
                    if ((Long) c.row().get(0) != expect++) {
                        throw new IllegalStateException("the index is out of order at " + c.row());
                    }
                    indexed++;
                }
            }
            if (indexed != k) {
                throw new IllegalStateException("the index holds " + indexed + " of " + k + " rows");
            }
            EntityWorkload.verifyKilled(engine, k / BATCH, BATCH);
            VectorWorkload.verifyKilled(engine, k / BATCH);
            return k;
        }
    }

    private static long count(ShardEngine engine) {
        long n = 0;
        try (Txn t = engine.begin(TxnOptions.snapshot()); RowCursor c = t.scan("seq")) {
            while (c.next()) {
                n++;
            }
        }
        return n;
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
        EntityWorkload.run(dir.resolve("entities"));
        VectorWorkload.run(dir.resolve("vectors"));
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
