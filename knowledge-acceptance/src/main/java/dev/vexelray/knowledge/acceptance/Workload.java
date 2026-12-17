package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.acceptance.model.Customer;
import dev.vexelray.knowledge.acceptance.model.Product;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.txn.ShardSettings;

import java.time.Instant;
import java.util.TreeSet;

/**
 * The acceptance workload (slice 1 plan §8.4, slice 2 plan §1.2, slice 3 plan §1.2, slice R plan §6.5), grown with each
 * slice, run by {@link WorkloadDaemon} on the engine of a shard-replica runtime, and by a
 * client on an engine over a link or embedded (slice 5 plan §1 items 3 and 8). Each part is a shard of its own and
 * runs in phases, each phase on a shard restarted since the last, as an operator restarts it:
 *
 * <ul>
 *   <li><b>things</b> (this class): 1 creates a table and writes rows in transactions; 2 reads every one back and
 *   checks it; 3 scans them by a secondary index.</li>
 *   <li><b>entities</b> ({@link EntityWorkload}): generated entity types with a hierarchy, an extension and references
 *   with each delete rule, queried with joins and aggregates; and its graph half ({@link GraphWorkload}).</li>
 *   <li><b>vectors</b> ({@link VectorWorkload}): two embedding versions of the products, searched in every mode, across
 *   a re-embedding and deletes.</li>
 *   <li><b>kill</b>: the kill test's writer ({@link Writer}), which commits batches until killed, and its check
 *   ({@link #verifyKilled}).</li>
 * </ul>
 *
 * <p>Small segments and memtables ({@link #SETTINGS}), so a run rolls the log, flushes and compacts.
 */
public final class Workload {

    /** Rows the things run writes. */
    static final int RECORDS = 1000;

    static final TableDef THING = TableDef.builder("thing")
            .column("name", ColumnType.TEXT).notNull()
            .column("weight", ColumnType.FLOAT8)
            .column("seen", ColumnType.TIMESTAMP)
            .column("blob", ColumnType.BYTES)
            .index("thing_name", "name")
            .build();

    /** The workload's shard settings, which {@link WorkloadStarter} provides in place of the shard's defaults. */
    static final ShardSettings SETTINGS = ShardSettings.defaults()
            .with(new StoreConfig(new LogConfig(16 << 10, 1 << 20), 32 << 10, 2048, 3, 2.0, 6));

    private Workload() {
    }

    /** One phase of {@code part}, answering what it found, for the result line. */
    public static String phase(Engine e, String part, int phase) {
        return switch (part) {
            case "things" -> things(e, phase);
            case "entities" -> EntityWorkload.phase(e, phase);
            case "vectors" -> VectorWorkload.phase(e, phase);
            case "kill" -> Long.toString(verifyKilled(e));
            default -> throw new IllegalArgumentException("no workload part '" + part + "'");
        };
    }

    // ---- things ----

    /** One phase of the things run: 1 writes, 2 reads back, 3 scans by index. Answers the rows it wrote or read. */
    static String things(Engine e, int phase) {
        switch (phase) {
            case 1 -> {
                check(e.ddl(Ddl.createTable(THING)));
                for (int i = 0; i < RECORDS; ) {
                    try (Txn t = e.begin(TxnOptions.snapshot())) {
                        for (int k = 0; k < 10; k++, i++) {
                            t.insert("thing", row(i));
                        }
                        check(t.commit(CommitOptions.none()));
                    }
                }
                return Integer.toString(RECORDS);
            }
            case 2 -> {
                TreeSet<Integer> read = new TreeSet<>();
                try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("thing")) {
                    while (c.next()) {
                        int i = number((String) c.row().get(0));
                        if (!c.row().equals(row(i)) || !read.add(i)) {
                            throw new IllegalStateException("row " + c.id() + " came back as " + c.row());
                        }
                    }
                }
                if (read.size() != RECORDS || read.first() != 0 || read.last() != RECORDS - 1) {
                    throw new IllegalStateException("read " + read.size() + " of " + RECORDS);
                }
                return Integer.toString(read.size());
            }
            case 3 -> {
                int prefixed = 0;
                try (Txn t = e.begin(TxnOptions.snapshot());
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
                return Integer.toString(prefixed);
            }
            default -> throw new IllegalArgumentException("the things run has no phase " + phase);
        }
    }

    static Row row(int i) {
        return Row.of("thing-" + i + (i % 3 == 0 ? "\0é😀" : ""), i * 0.5,
                Instant.ofEpochSecond(1_700_000_000L + i, 1000L * i), new byte[] {(byte) i, 0, (byte) 0xFF});
    }

    /** The number in a thing's name: {@code thing-12} and {@code thing-12\0é😀} are 12. */
    static int number(String name) {
        int end = name.indexOf('\0');
        return Integer.parseInt(name.substring("thing-".length(), end < 0 ? name.length() : end));
    }

    // ---- the kill test (slice 1 plan §8.4, slice R plan §1 item 6) ----

    /** Rows numbered 0, 1, 2, ..., each number unique. */
    static final TableDef SEQ = TableDef.builder("seq")
            .column("n", ColumnType.INT8).notNull()
            .uniqueIndex("seq_n", "n")
            .build();

    /** Rows per commit. */
    static final int BATCH = 5;

    /**
     * The kill test's writer: each {@link #batch()} commits {@link #BATCH} rows numbered on from what is there, with an
     * order, an edge and an embedded product in the same commit, and answers the last row's number once the commit is
     * durable. Killing it at any moment must leave every acknowledged row, and no part of a commit. A writer restarted
     * on the same shard numbers on from what survived.
     */
    public static final class Writer {
        private final Engine engine;
        private final Ref<Customer> customer;
        private final Ref<Product> product;
        private long next;

        public Writer(Engine engine) {
            this.engine = engine;
            if (engine.table("seq").isEmpty()) {
                check(engine.ddl(Ddl.createTable(SEQ)));
            }
            this.next = count(engine);
            @SuppressWarnings("unchecked") Ref<Product>[] p = new Ref[1];
            this.customer = EntityWorkload.ensure(engine, p)[0];
            this.product = p[0];
        }

        public long batch() {
            try (Txn t = engine.begin(TxnOptions.snapshot())) {
                for (int k = 0; k < BATCH; k++) {
                    t.insert("seq", Row.of(next + k));
                }
                EntityWorkload.order(t, customer, product, next, BATCH);    // in the same commit
                VectorWorkload.product(t, next);
                check(t.commit(CommitOptions.none()));
            }
            next += BATCH;
            return next - 1;
        }
    }

    /**
     * What a killed writer left: the rows are numbered exactly 0 to k − 1, k a whole number of batches, and the unique
     * index holds each once. Answers k, which the caller checks covers every acknowledged row.
     */
    static long verifyKilled(Engine engine) {
        if (engine.table("seq").isEmpty()) {
            return 0;
        }
        TreeSet<Long> seen = new TreeSet<>();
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

    private static long count(Engine engine) {
        long n = 0;
        try (Txn t = engine.begin(TxnOptions.snapshot()); RowCursor c = t.scan("seq")) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    private static void check(Outcome o) {
        if (!o.committed()) {
            throw new IllegalStateException("did not commit: " + o);
        }
    }
}
