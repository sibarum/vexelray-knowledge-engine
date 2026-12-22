package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.SpaceType;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.client.Embedder;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.EmbedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan §1 item 8: changing the model under a populated table that is written and searched throughout. {@code
 * doc@v2} is made asynchronous and filled by an embedder that is killed midway and started again, made active, then the
 * default; {@code doc@v1} is then retired and dropped. A search of {@code doc} is answered at every moment, by v1 before
 * the timestamp of the switch and by v2 from it on. The embedder is a role that may write vectors and not the text
 * (item 9).
 */
final class UpgradeTest {

    static final TableDef DOC = TableDef.builder("page").column("text", ColumnType.TEXT).notNull().build();
    static final int DOCS = 300;
    static final int K = 10;

    static EmbeddingDef version(String key, int dims, boolean synchronous) {
        return new EmbeddingDef(key, List.of("page"), List.of("text"), ElementType.FLOAT32, dims, synchronous, List.of(),
                null, EmbeddingState.BUILDING);
    }

    static final SpaceType V2 = () -> version("doc@v2", 3, false);

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine e;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS.with(new EmbedSettings(1_000, 500_000, 64)), driver);
    }

    @AfterEach
    void close() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    /** A model of {@code dims} dimensions. */
    static Vec model(int dims, String text) {
        float[] v = new float[dims];
        for (int i = 0; i < dims; i++) {
            v[i] = 1 + Math.floorMod(text.hashCode() * (i + 7), 97);
        }
        return Vec.float32(v);
    }

    void ok(Ddl d) {
        Outcome o = e.ddl(d);
        assertTrue(o.committed(), o::toString);
    }

    /** Writes a page, and its vector in v1 while that is enforced, in one commit. */
    boolean write(Id id, String text) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Id at = id;
            if (at == null) {
                at = t.insert("page", Row.of(text));
            } else {
                t.update("page", at, Row.of(text));
            }
            EmbeddingDef v1 = t.embedding("doc@v1").orElse(null);
            if (v1 != null && v1.state() != EmbeddingState.RETIRED) {
                t.embed("page", at, "doc@v1", model(2, text), null);
            }
            return t.commit(CommitOptions.none()).committed();
        }
    }

    /** One search of {@code doc}: which version answered it, at which snapshot, and how many it gave. */
    record Answer(Timestamp at, String line, int rows) {
    }

    Answer search(int n) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            int dims = t.embedding("doc").orElseThrow().dims();
            QueryResult r = t.query(IrText.parseRel("(nearest (scan page c) c doc cosine (vec float32 " + dims + " \""
                    + Base64.getEncoder().encodeToString(model(dims, "query " + n).encoded()) + "\") " + K + " -)"));
            return new Answer(t.snapshot(), r.audit().vectors().getFirst(), r.rows().size());
        }
    }

    /** What kills an embedder: not an exception that a model throws, so nothing in it is caught or tidied. */
    static final class Killed extends Error {
    }

    @Test
    void theModelIsChangedUnderAPopulatedTable() throws Exception {
        ok(Ddl.createTable(DOC));
        ok(Ddl.createEmbedding(version("doc@v1", 2, true)));
        ok(Ddl.setEmbeddingState("doc@v1", EmbeddingState.ACTIVE));
        ok(Ddl.setEmbeddingState("doc@v1", EmbeddingState.DEFAULT));
        for (int i = 0; i < DOCS; i++) {
            assertTrue(write(null, "page " + i));
        }
        List<Id> ids = new ArrayList<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("page")) {
            while (c.next()) {
                ids.add(c.id());
            }
        }
        for (SecurityChange c : List.of(new SecurityChange.CreateRole(Role.user("embedder")),
                new SecurityChange.AddGrant(Grant.on("embedder", Action.EMBED, "page")),
                new SecurityChange.AddGrant(Grant.on("embedder", Action.SELECT, "page", "text")))) {
            assertTrue(e.security().change(c).committed());
        }

        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger written = new AtomicInteger();
        Queue<Answer> answers = new ConcurrentLinkedQueue<>();
        AtomicBoolean embedding = new AtomicBoolean(true);
        try (ExecutorService pool = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory())) {
            List<Future<?>> all = new ArrayList<>();
            try {
                all.add(pool.submit(() -> {
                    Random r = new Random(5);
                    for (int i = 0; !stop.get(); i++) {
                        if (write(i % 10 == 0 ? null : ids.get(r.nextInt(ids.size())), "written " + i)) {
                            written.incrementAndGet();
                        }
                        Thread.sleep(1);
                    }
                    return null;
                }));
                all.add(pool.submit(() -> {
                    for (int i = 0; !stop.get(); i++) {
                        answers.add(search(i));
                    }
                }));

                ok(Ddl.createEmbedding(V2.embedding()));
                Engine first = Hosts.as(e, "embedder");
                assertThrows(AccessDenied.class, () -> {
                    try (Txn t = first.begin(TxnOptions.snapshot())) {
                        t.update("page", ids.getFirst(), Row.of("not its to change"));
                    }
                });
                // The first is killed with a batch in the model, midway: what it had taken is never sent.
                Embedder[] dying = new Embedder[1];
                dying[0] = Embedder.of(first, V2, texts -> {
                    if (dying[0].landed() > DOCS / 3) {
                        throw new Killed();
                    }
                    return texts.stream().map(x -> model(3, x)).toList();
                });
                assertThrows(Killed.class, () -> EmbedderTest.step(dying[0], () -> false));
                assertTrue(!e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE)).committed(), "it is not filled");

                Engine second = Hosts.as(e, "embedder");
                Future<Long> embedder = pool.submit(() -> {
                    try (Embedder m = Embedder.of(second, V2, texts -> texts.stream().map(x -> model(3, x)).toList())) {
                        while (embedding.get()) {
                            if (!m.step()) {
                                Thread.sleep(1);
                            }
                        }
                        assertEquals(0, m.failed());
                        return m.landed();
                    }
                });
                all.add(embedder);
                Outcome active;
                long end = System.nanoTime() + 60_000_000_000L;
                do {
                    active = e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE));
                    assertTrue(System.nanoTime() < end, "never active: " + active);
                    assertFalse(embedder.isDone(), "the embedder stopped");
                } while (!active.committed());

                Timestamp switched = ((Outcome.Committed) e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.DEFAULT)))
                        .commitTs();
                awaitAnswers(answers, 5, all);
                // On a busy machine the upgrade may outrun the writer: both versions stay until it has written enough.
                for (long until = System.nanoTime() + 30_000_000_000L; written.get() <= 50; Thread.sleep(1)) {
                    assertTrue(System.nanoTime() < until && !all.get(0).isDone(), "only " + written + " written");
                }
                ok(Ddl.setEmbeddingState("doc@v1", EmbeddingState.RETIRED));
                ok(Ddl.dropEmbedding("doc@v1"));
                awaitAnswers(answers, 5, all);
                stop.set(true);
                all.get(0).get();
                all.get(1).get();

                // Whatever was written has its vector in the end, and a search that waits for that misses none.
                try (Txn t = e.begin(TxnOptions.snapshot().covering("doc")); RowCursor c = t.scan("page")) {
                    while (c.next()) {
                        Embedded v = t.vector("page", c.id(), "doc@v2").orElseThrow();
                        assertFalse(v.stale());
                        assertEquals(model(3, (String) c.row().get(0)), v.vec());
                    }
                }
                embedding.set(false);
                assertTrue(embedder.get() > DOCS / 3);

                int before = 0;
                int after = 0;
                for (Answer a : answers) {
                    boolean v1 = a.at().isBefore(switched);
                    assertTrue(a.line().startsWith(v1 ? "doc@v1 " : "doc@v2 "), a + ", switched at " + switched);
                    assertEquals(K, a.rows(), a::toString);
                    if (v1) {
                        before++;
                    } else {
                        after++;
                    }
                }
                System.out.println("UpgradeTest: " + written + " written, " + before + " searches by v1, " + after
                        + " by v2");
                assertTrue(before > 10 && after >= 10 && written.get() > 50, before + ", " + after + ", " + written);
            } finally {
                stop.set(true);
                embedding.set(false);
            }
        }
    }

    /** Waits for {@code more} searches begun after now; fails if one of those that run has failed. */
    private static void awaitAnswers(Queue<Answer> answers, int more, List<Future<?>> running) throws Exception {
        int want = answers.size() + more + 1;
        long end = System.nanoTime() + 30_000_000_000L;
        while (answers.size() < want) {
            assertTrue(System.nanoTime() < end, "no searches are answered");
            for (Future<?> f : running) {
                if (f.isDone()) {
                    f.get();
                }
            }
            Thread.sleep(1);
        }
    }
}
