package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.client.Embedder;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan P-16's embedding numbers, with a model that costs nothing, so they are the engine's own:
 *
 * <ul>
 *   <li><b>filling:</b> from creating an asynchronous version of {@link #DIMS} dimensions over {@link #DOCS} documents
 *   until it covers them all, by one {@link Embedder}. Beside it, the same number of micro-commits of a row that holds
 *   as many bytes, from a stream that waits for nothing: what the work, its leases and its checks cost is the
 *   difference.</li>
 *   <li><b>an edit's coverage:</b> from an edit's acknowledgement until a transaction that waits for it has begun,
 *   with an embedder that looks for work every millisecond.</li>
 * </ul>
 *
 * <p>In process on daemons, and through a client over in-VM and loopback TCP, each on the default settings and a real
 * directory, all open at once and measured in alternating rounds. Twice: first with all of a store in its memtable, then
 * with {@link #SEGMENTS} memtables' worth of it in segments, where every look at the catalog reads files. It prints the numbers and bounds none: P-16 leaves the
 * bounds to the author.
 */
final class EmbedThroughputTest {

    static final int DOCS = Integer.getInteger("knowledge.embed.docs", 2_000);
    static final int ROUNDS = Integer.getInteger("knowledge.embed.rounds", 2);
    static final int BATCH = Integer.getInteger("knowledge.embed.batch", Embedder.BATCH);
    /** How many memtables of rows are written before the second measurement. */
    static final int SEGMENTS = 3;
    static final int EDITS = 100;
    static final int WARM = 50;
    static final int DIMS = 768;

    static final TableDef DOC = TableDef.builder("doc").column("text", ColumnType.TEXT).notNull().build();
    static final TableDef RAW = TableDef.builder("raw").column("vec", ColumnType.BYTES).notNull().build();

    /** The model's one vector. */
    static final Vec VEC = vec();

    @TempDir
    Path dir;

    static Vec vec() {
        float[] v = new float[DIMS];
        for (int i = 0; i < DIMS; i++) {
            v[i] = 1 + i % 13;
        }
        return Vec.float32(v);
    }

    static EmbeddingDef version(int n) {
        return new EmbeddingDef("doc@v" + n, List.of("doc"), List.of("text"), ElementType.FLOAT32, DIMS, false, List.of(),
                null, EmbeddingState.BUILDING);
    }

    static void ok(Outcome o) {
        assertTrue(o.committed(), o::toString);
    }

    static Embedder embedder(Engine e, int n) {
        return Embedder.of(e, () -> version(n), texts -> texts.stream().map(t -> VEC).toList()).batch(BATCH);
    }

    static List<Id> fill(Engine e) {
        ok(e.ddl(Ddl.createTable(DOC)));
        ok(e.ddl(Ddl.createTable(RAW)));
        List<Id> ids = new ArrayList<>();
        while (ids.size() < DOCS) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int i = 0; i < 500; i++) {
                    ids.add(t.insert("doc", Row.of("the text of document " + ids.size())));
                }
                ok(t.commit(CommitOptions.none()));
            }
        }
        return ids;
    }

    /** Vectors a second, from creating version {@code n} until every document is covered. */
    static double vectors(Engine e, int n) throws InterruptedException {
        long start = System.nanoTime();
        ok(e.ddl(Ddl.createEmbedding(version(n))));
        try (Embedder m = embedder(e, n)) {
            while (m.landed() < DOCS) {
                if (!m.step()) {
                    Thread.sleep(1);
                }
            }
            e.begin(TxnOptions.snapshot().covering("doc@v" + n)).close();
            double took = (System.nanoTime() - start) / 1e9;
            assertEquals(0, m.failed() + m.refused());
            return DOCS / took;
        }
    }

    /** Commits a second: as many rows of as many bytes, from a stream. */
    static double rows(Engine e) {
        byte[] bytes = VEC.encoded();
        List<CompletableFuture<Outcome>> sent = new ArrayList<>(DOCS);
        long start = System.nanoTime();
        try (CommitStream s = e.stream()) {
            for (int i = 0; i < DOCS; i++) {
                sent.add(s.send(List.of(Write.put("raw", s.newId("raw"), Row.of(bytes)))));
            }
        }
        sent.forEach(o -> ok(o.join()));
        return DOCS / ((System.nanoTime() - start) / 1e9);
    }

    /** Nanoseconds from an edit's acknowledgement until it is covered, with version {@code n}'s embedder running. */
    static long[] edits(Engine e, int n, List<Id> ids) throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread embedding = Thread.ofPlatform().daemon().start(() -> {
            try (Embedder m = embedder(e, n)) {
                while (!stop.get()) {
                    if (!m.step()) {
                        Thread.sleep(1);
                    }
                }
            } catch (Throwable x) {
                failure.set(x);
            }
        });
        long[] took = new long[EDITS];
        try {
            for (int i = -WARM; i < EDITS; i++) {
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    t.update("doc", ids.get(Math.floorMod(i, ids.size())), Row.of("edit " + n + " " + i));
                    ok(t.commit(CommitOptions.none()));
                }
                long start = System.nanoTime();
                e.begin(TxnOptions.snapshot().covering("doc@v" + n)).close();
                if (i >= 0) {
                    took[i] = System.nanoTime() - start;
                }
            }
        } finally {
            stop.set(true);
            embedding.join();
        }
        assertEquals(null, failure.get());
        return took;
    }

    /** Writes {@link #SEGMENTS} memtables of rows, in large transactions, which the daemons flush. */
    static void grow(Engine e) {
        byte[] bytes = VEC.encoded();
        long memtable = ShardSettings.defaults().store().memtableBytes();
        for (long written = 0; written < SEGMENTS * memtable; ) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int i = 0; i < 1_000; i++, written += bytes.length) {
                    t.insert("raw", Row.of(bytes));
                }
                ok(t.commit(CommitOptions.none()));
            }
        }
    }

    /** The slowest and the fastest round, and the median: a round is under a tenth of a second, so one stall shows. */
    static String range(List<Double> rates) {
        double[] r = rates.stream().mapToDouble(x -> x).sorted().toArray();
        return String.format("%,.0f to %,.0f (median %,.0f)", r[0], r[r.length - 1], r[r.length / 2]);
    }

    @Test
    void fillingAVersionAndCoveringAnEdit() throws Exception {
        String at = ClientHost.address("tcp");
        List<String> names = List.of("in process", "through the client over in-VM", "over loopback TCP");
        try (Engine d = new DaemonHost().open(new DirectoryFileIO(Files.createDirectories(dir.resolve("daemons"))),
                     ShardSettings.defaults());
             Engine c = new ClientHost().open(new DirectoryFileIO(Files.createDirectories(dir.resolve("client"))),
                     ShardSettings.defaults());
             Engine t = ClientHost.open(new DirectoryFileIO(Files.createDirectories(dir.resolve("tcp"))),
                     ShardSettings.defaults(), at, at).engine()) {
            List<Engine> engines = List.of(d, c, t);
            List<List<Id>> ids = new ArrayList<>();
            for (Engine e : engines) {
                ids.add(fill(e));
            }
            measure("in the memtable", engines, names, ids, 0, 1);
            engines.forEach(EmbedThroughputTest::grow);
            measure("with " + SEGMENTS + " memtables written", engines, names, ids, ROUNDS + 1, 0);
        }
    }

    /** {@link #ROUNDS} rounds on each engine, after {@code warm} that count for nothing; versions are numbered after {@code from}. */
    private static void measure(String when, List<Engine> engines, List<String> names, List<List<Id>> ids, int from,
                                int warm) throws Exception {
        List<List<Double>> filled = new ArrayList<>();
        List<List<Double>> raw = new ArrayList<>();
        List<List<long[]>> covered = new ArrayList<>();
        for (int k = 0; k < engines.size(); k++) {
            filled.add(new ArrayList<>());
            raw.add(new ArrayList<>());
            covered.add(new ArrayList<>());
        }
        for (int round = 0; round < warm + ROUNDS; round++) {
            int n = from + round + 1;
            for (int k = 0; k < engines.size(); k++) {
                Engine e = engines.get(k);
                double v = vectors(e, n);
                double r = rows(e);
                long[] took = edits(e, n, ids.get(k));
                ok(e.ddl(Ddl.setEmbeddingState("doc@v" + n, EmbeddingState.RETIRED)));
                ok(e.ddl(Ddl.dropEmbedding("doc@v" + n)));
                if (round >= warm) {
                    filled.get(k).add(v);
                    raw.get(k).add(r);
                    covered.get(k).add(took);
                }
            }
        }
        StringBuilder out = new StringBuilder("[embed] " + DOCS + " vectors of " + DIMS + " dimensions by a model that"
                + " costs nothing, " + when);
        for (int k = 0; k < engines.size(); k++) {
            long[] all = covered.get(k).stream().flatMapToLong(Arrays::stream).sorted().toArray();
            out.append(String.format("; %s: %s vectors/s, against %s commits/s of as many bytes, and an edit covered in"
                    + " median %.2f ms, p99 %.2f ms", names.get(k), range(filled.get(k)), range(raw.get(k)),
                    all[all.length / 2] / 1e6, all[all.length * 99 / 100] / 1e6));
        }
        System.out.println(out);
    }
}
