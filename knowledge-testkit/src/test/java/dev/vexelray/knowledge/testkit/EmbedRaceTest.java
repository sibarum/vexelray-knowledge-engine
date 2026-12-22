package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.EmbedSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan §1 item 6: a vector never lands on text it was not computed from. Three embedders with random delays
 * race writers that edit, delete, insert and change texts back. The model encodes the text in the vector, so a vector
 * tells what it was computed from, and the checker compares that with the text its entity had at the vector's commit
 * timestamp ({@code vector_matches}). A reader checks the same of open snapshots: a vector not marked stale is of the
 * text beside it. An embedder that skips the token's check is caught by both.
 */
final class EmbedRaceTest {

    static final String SPACE = EmbedWorkTest.N1;
    static final int TEXTS = 4;                                 // few, so texts are often changed back
    static final int NOTES = 24;

    /** {@code -Dknowledge.embed.race.seconds}: how long the race runs. */
    static final int SECONDS = Integer.getInteger("knowledge.embed.race.seconds", 8);

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine e;

    /** Each entity's text from each commit on; {@code -1} once deleted. */
    final Map<Id, TreeMap<Timestamp, Integer>> texts = new ConcurrentHashMap<>();

    /** A vector committed at {@code at}, computed from {@code text}. */
    record Landed(Id id, int text, Timestamp at) {
    }

    /** An entity without its current vector in the snapshot {@code at}, of which a search said it is covered so far. */
    record Lacking(Id id, Timestamp at, Timestamp covered) {
    }

    final Queue<Lacking> lacking = new ConcurrentLinkedQueue<>();

    /** Those last changed at or before the timestamp the search said was covered. */
    List<String> uncovered() {
        List<String> out = new ArrayList<>();
        for (Lacking l : lacking) {
            Map.Entry<Timestamp, Integer> changed = texts.get(l.id()).floorEntry(l.at());
            if (changed == null || !changed.getKey().isAfter(l.covered())) {
                out.add(l + ", but it was last changed at " + changed);
            }
        }
        return out;
    }

    final Queue<Landed> landed = new ConcurrentLinkedQueue<>();
    final Queue<String> misread = new ConcurrentLinkedQueue<>();
    final AtomicInteger stale = new AtomicInteger();
    final AtomicInteger conflicts = new AtomicInteger();
    final AtomicInteger snapshots = new AtomicInteger();
    final List<Id> notes = java.util.Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS.with(new EmbedSettings(1_000, 200_000, 64)), driver);
        assertTrue(e.ddl(Ddl.createTable(EmbedWorkTest.NOTE)).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(EmbedWorkTest.space(SPACE, false, EmbeddingState.BUILDING))).committed());
        Random r = new Random(1);
        for (int i = 0; i < NOTES; i++) {
            insert(r);
        }
    }

    @AfterEach
    void close() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Vec model(Row sources) {
        return Vec.float32(1 + number(sources), 1);
    }

    static int number(Row sources) {
        return Integer.parseInt((String) sources.get(0));
    }

    static int textOf(Vec v) {
        return Math.round(v.widened()[0]) - 1;
    }

    private void wrote(Id id, int text, Outcome o) {
        if (o instanceof Outcome.Committed(Timestamp ts)) {
            TreeMap<Timestamp, Integer> h = texts.computeIfAbsent(id, k -> new TreeMap<>());
            synchronized (h) {
                h.put(ts, text);
            }
        }
    }

    private void insert(Random r) {
        int text = r.nextInt(TEXTS);
        Id[] id = new Id[1];
        Outcome o = EntityTest.commit(e, t -> id[0] = t.insert("note", Row.of(Integer.toString(text), null)));
        assertTrue(o.committed(), o::toString);
        wrote(id[0], text, o);
        notes.add(id[0]);
    }

    private void write(Random r) {
        int i = r.nextInt(notes.size());
        Id id = notes.get(i);
        if (r.nextInt(12) == 0) {
            Outcome o = EntityTest.commit(e, t -> t.delete("note", id));
            if (o.committed() && notes.remove(id)) {
                wrote(id, -1, o);
                insert(r);
            }
        } else {
            int text = r.nextInt(TEXTS);
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                if (t.get("note", id).isPresent()) {
                    t.update("note", id, Row.of(Integer.toString(text), null));
                    wrote(id, text, t.commit(CommitOptions.none()));
                }
            }
        }
    }

    /** Takes work, runs the model, dawdles, and sends the vectors back, some checked at a snapshot from before it did. */
    private void embedOnce(Random r, CommitStream s, boolean honest) {
        List<EmbedWork> work = e.take(SPACE, 1 + r.nextInt(8));
        Timestamp before = e.coverage(SPACE).position();
        if (work.isEmpty()) {
            LockSupport.parkNanos(200_000);
            return;
        }
        LockSupport.parkNanos(r.nextInt(4) * 1_000_000L);
        List<CompletableFuture<?>> sent = new ArrayList<>();
        for (EmbedWork w : work) {
            CompletableFuture<Outcome> o;
            if (honest) {
                o = s.send(r.nextInt(3) == 0 ? before : null, List.of(Write.embed(w, SPACE, model(w.sources()), null)),
                        CommitOptions.none());
            } else {
                // The check removed: the vector is given to whatever text is there now.
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    if (t.get("note", w.id()).isEmpty()) {
                        continue;
                    }
                    t.embed("note", w.id(), SPACE, model(w.sources()), null);
                    o = t.commitAsync(CommitOptions.none());
                }
            }
            sent.add(o.thenAccept(x -> {
                switch (x) {
                    case Outcome.Committed(Timestamp at) -> landed.add(new Landed(w.id(), number(w.sources()), at));
                    case Outcome.Stale y -> stale.incrementAndGet();
                    case Outcome.Conflict y -> conflicts.incrementAndGet();
                    default -> throw new AssertionError(x.toString());
                }
            }));
        }
        CompletableFuture.allOf(sent.toArray(CompletableFuture[]::new)).join();
    }

    /**
     * One snapshot, read through: each vector not marked stale is of the text beside it. A search of the same snapshot
     * says how far it is covered; which entities lack their vector in it is kept, to be checked against that after.
     */
    private void readOnce() {
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("note")) {
            // Now and then a snapshot is searched after more has landed: what is said must be of the snapshot.
            LockSupport.parkNanos(snapshots.get() % 4 == 0 ? 20_000_000L : 0);
            Timestamp covered = CoveringTest.covered(t.query(CoveringTest.nearest(SPACE, NOTES * 2)));
            while (c.next()) {
                Embedded v = t.vector("note", c.id(), SPACE).orElse(null);
                if (v == null || v.stale()) {
                    lacking.add(new Lacking(c.id(), t.snapshot(), covered));
                }
                if (v != null && !v.stale() && textOf(v.vec()) != number(c.row())) {
                    misread.add("at " + t.snapshot() + " " + c.id() + " is " + number(c.row()) + " with a vector of "
                            + textOf(v.vec()));
                }
            }
            snapshots.incrementAndGet();
        }
    }

    /** The vectors that landed on another text than they were computed from. */
    List<String> mismatched() {
        List<String> out = new ArrayList<>();
        for (Landed l : landed) {
            Map.Entry<Timestamp, Integer> at = texts.get(l.id()).floorEntry(l.at());
            if (at == null || at.getValue() != l.text()) {
                out.add(l + ", but its text then was " + at);
            }
        }
        return out;
    }

    void race(boolean honest, long nanos) throws Exception {
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicBoolean embedding = new AtomicBoolean(true);
        try (ExecutorService pool = Executors.newThreadPerTaskExecutor(Thread.ofPlatform().daemon().factory())) {
            List<Future<?>> writers = new ArrayList<>();
            List<Future<?>> embedders = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) {
                    Random r = new Random(100 + i);
                    writers.add(pool.submit(() -> {
                        while (writing.get()) {
                            write(r);
                            LockSupport.parkNanos(r.nextInt(400_000));
                        }
                    }));
                }
                writers.add(pool.submit(() -> {
                    while (writing.get()) {
                        readOnce();
                    }
                }));
                for (int i = 0; i < 3; i++) {
                    Random r = new Random(200 + i);
                    embedders.add(pool.submit(() -> {
                        try (CommitStream s = e.stream()) {
                            while (embedding.get()) {
                                embedOnce(r, s, honest);
                            }
                        }
                    }));
                }
                Thread.sleep(nanos / 1_000_000);
                writing.set(false);
                for (Future<?> f : writers) {
                    f.get();
                }
                if (honest) {
                    // With nobody writing, the embedders cover everything written.
                    Timestamp last = texts.values().stream().map(TreeMap::lastKey).max(Timestamp::compareTo).orElseThrow();
                    long end = System.nanoTime() + 30_000_000_000L;
                    for (CoverageInfo i = e.coverage(SPACE); i.covered().isBefore(last); i = e.coverage(SPACE)) {
                        assertTrue(System.nanoTime() < end, "never covered to " + last + ": " + i);
                        Thread.sleep(1);
                    }
                }
            } finally {
                writing.set(false);
                embedding.set(false);
            }
            for (Future<?> f : embedders) {
                f.get();
            }
        }
    }

    @Test
    void aVectorNeverLandsOnTextItWasNotComputedFrom() throws Exception {
        race(true, SECONDS * 1_000_000_000L);
        assertEquals(List.of(), mismatched());
        assertEquals(List.of(), List.copyOf(misread));
        assertEquals(List.of(), uncovered());
        long told = lacking.stream().filter(l -> l.covered().isAfter(Timestamp.ZERO)).count();
        assertTrue(told > 20, told + " of " + lacking.size() + " had a coverage to check");
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("note")) {
            while (c.next()) {
                Embedded v = t.vector("note", c.id(), SPACE).orElseThrow();
                assertFalse(v.stale(), "covered, but " + c.id() + "'s vector is stale");
                assertEquals(number(c.row()), textOf(v.vec()));
            }
        }
        String raced = landed.size() + " landed, " + stale + " stale, " + conflicts + " conflicts, " + snapshots
                + " snapshots";
        System.out.println("EmbedRaceTest: " + raced);
        assertTrue(landed.size() > 100 && stale.get() > 20 && conflicts.get() > 20 && snapshots.get() > 20, raced);
    }

    /** The checkers check: an embedder that gives its vector to whatever text is there now is caught by both. */
    @Test
    void anEmbedderThatSkipsTheCheckIsCaught() throws Exception {
        for (int i = 0; i < 20 && (mismatched().isEmpty() || misread.isEmpty()); i++) {
            race(false, 500_000_000L);
        }
        assertFalse(mismatched().isEmpty(), "no vector landed on another text");
        assertFalse(misread.isEmpty(), "no snapshot showed one");
    }
}
