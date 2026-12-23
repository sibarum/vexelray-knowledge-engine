package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.time.ManualClock;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.txn.Step;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan §6.1 and W1, the wake signal: every place that queues work for a step wakes it, each shown on its
 * own with a recording wakeup; and a workload over every step, through a restart, finishes on a driver that steps
 * only on wakes, as the runtime's daemons will.
 */
final class WakeTest {

    static final long T0 = 1_800_000_000_000_000L;      // microseconds

    final FaultyFileIO io = new FaultyFileIO();
    final List<AutoCloseable> open = new ArrayList<>();
    final List<WakeDriver> drivers = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : open.reversed()) {
            c.close();
        }
        for (WakeDriver d : drivers) {
            if (d.failure() != null) {
                throw new AssertionError("a step failed", d.failure());
            }
        }
    }

    // ---- each path on its own ----

    final List<String> woken = Collections.synchronizedList(new ArrayList<>());
    ManualDriver manual;

    /** {@code call}, on another thread, with every step called until it answers. */
    <T> T run(Supplier<T> call) {
        CompletableFuture<T> f = CompletableFuture.supplyAsync(call);
        for (int i = 0; i < 1_000_000 && !f.isDone(); i++) {
            manual.stepAll();
        }
        return f.join();
    }

    /** What was woken since the last look, and forgets it. */
    List<String> woken() {
        synchronized (woken) {
            List<String> out = List.copyOf(woken);
            woken.clear();
            return out;
        }
    }

    /** Steps the step named {@code name} once. */
    void step(String name) {
        manual.stepAll(Predicate.isEqual(name));
    }

    /** Waits until the step named {@code name} is woken, for something on another thread. */
    void awaitWake(String name) throws InterruptedException {
        for (int i = 0; i < 10_000 && !woken.contains(name); i++) {
            Thread.sleep(1);
        }
        assertTrue(woken.contains(name), name + " was never woken: " + woken);
    }

    @Test
    void everyQueueingPathWakesItsStep() throws Exception {
        ManualClock clock = new ManualClock(T0);
        // A lease longer than the test, whose reads would wake the sequencer too (LeadTest shows that).
        Shard shard = Shard.open(io, EngineTest.SETTINGS.with(clock).with(new ReplicaSettings(3_600_000_000L, 8)),
                woken::add);
        open.add(shard);
        assertEquals(Step.NAMES, woken(), "each step once as the shard opens, for what recovery left");
        ShardEngine e = new ShardEngine(shard);
        manual = new ManualDriver();
        manual.start(shard.steps());

        assertTrue(run(() -> e.ddl(Ddl.createTable(BuildTest.ITEM))).committed());
        woken();

        // The sequencer: a commit handed in.
        Txn t = e.begin(TxnOptions.snapshot());
        for (int i = 0; i < 400; i++) {
            t.insert("item", Row.of("a long enough name to fill the memtable soon, number " + i, i % 7));
        }
        woken();
        CompletableFuture<Outcome> o = t.commitAsync(CommitOptions.none());
        assertEquals(List.of(Step.SEQUENCER), woken(), "a commit handed in");

        // The flusher: a memtable frozen, as the commit is applied past the memtable's size.
        step(Step.SEQUENCER);
        assertTrue(o.join().committed());
        t.close();
        assertEquals(List.of(Step.FLUSHER), woken(), "a memtable frozen, and nothing else: no vectors, no catalog");

        // The compactor: a segment written.
        step(Step.FLUSHER);
        assertEquals(List.of(Step.COMPACTOR), woken(), "a segment written");
        assertFalse(manual.stepAll(Predicate.isEqual(Step.COMPACTOR)), "one segment is no run to merge: too early is harmless");

        // The builder: a build registered by a catalog commit, readable only after the publish; then its batches.
        CompletableFuture<Outcome> ddl = CompletableFuture.supplyAsync(() ->
                e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))));
        awaitWake(Step.SEQUENCER);
        woken();
        step(Step.SEQUENCER);
        assertTrue(woken().contains(Step.BUILDER), "a build registered");
        step(Step.BUILDER);
        assertEquals(List.of(Step.SEQUENCER), woken(), "a backfill queued");
        step(Step.SEQUENCER);
        assertTrue(woken().contains(Step.BUILDER), "the backfill durable, which the builder waits for (its entries"
                + " may fill a memtable too)");
        for (int i = 0; i < 1_000_000 && !ddl.isDone(); i++) {
            manual.stepAll();
        }
        assertTrue(ddl.join().committed());
        BuildTest.assertExact(e, "item_n");

        // The vector step: a commit's vector changes fed, and a catalog change.
        assertTrue(run(() -> e.register(KbSchema.INSTANCE)).committed());
        assertTrue(run(() -> e.ddl(Ddl.createEmbedding(VectorFileTest.V9))).committed());
        manual.runUntilIdle();
        Random r = new Random(7);
        Txn v = e.begin(TxnOptions.snapshot());
        Ref<Doc> doc = v.newRef(Doc_.TYPE);
        v.put(new Doc(doc, "Keels", null));
        Ref<Chunk> chunk = v.newRef(Chunk_.TYPE);
        v.put(new Chunk(chunk, doc, "chunk", 0));
        v.embed(DocV1_.SPACE, chunk, VectorFileTest.random(r), null);
        CompletableFuture<Outcome> embedded = v.commitAsync(CommitOptions.none());
        woken();
        step(Step.SEQUENCER);
        assertTrue(embedded.join().committed());
        v.close();
        assertTrue(woken().contains(Step.VECTORS), "vector changes fed");
        manual.runUntilIdle();
        woken();
        assertTrue(run(() -> e.ddl(Ddl.dropEmbedding(VectorFileTest.V9.key()))).committed());
        assertTrue(woken().contains(Step.VECTORS), "a catalog change");

        // The sequencer again: an allocation that finds the ID reservation due for renewal.
        manual.runUntilIdle();
        woken();
        clock.set(T0 + 7_000_000);                       // past the renewal point, within the reservation
        Txn ids = e.begin(TxnOptions.snapshot());
        ids.newRef(Doc_.TYPE);
        assertEquals(List.of(Step.SEQUENCER), woken(), "the reservation due for renewal");
        ids.close();
        assertTrue(manual.stepAll(Predicate.isEqual(Step.SEQUENCER)), "the renewal rides in the next force");
    }

    // ---- a workload on wakes alone ----

    ShardEngine openOnWakes() throws IOException {
        WakeDriver d = new WakeDriver();
        drivers.add(d);
        ShardEngine e = ShardEngine.open(io, VectorFileTest.SETTINGS, d);
        open.add(e);
        return e;
    }

    static void awaitIdle(WakeDriver d) throws InterruptedException {
        assertTrue(d.awaitIdle(20, 30_000), "the steps never went idle");
        assertEquals(null, d.failure());
    }

    @Test
    void aWorkloadOverEveryStepRunsOnWakesAlone() throws Exception {
        ShardEngine e = openOnWakes();
        WakeDriver d = drivers.getLast();
        Random r = new Random(42);
        assertTrue(e.register(KbSchema.INSTANCE).committed());
        assertTrue(e.ddl(Ddl.createEmbedding(VectorFileTest.V9)).committed());
        List<Ref<Chunk>> chunks = new ArrayList<>();
        assertTrue(EntityTest.commit(e, t -> {
            Ref<Doc> doc = t.newRef(Doc_.TYPE);
            t.put(new Doc(doc, "Rudders", null));
            for (int i = 0; i < 30; i++) {
                Ref<Chunk> ref = t.newRef(Chunk_.TYPE);
                chunks.add(ref);
                t.put(new Chunk(ref, doc, "chunk", i));
                t.embed(DocV1_.SPACE, ref, VectorFileTest.random(r), null);
                t.embed("chunk", ref.id(), "doc@v9", VectorFileTest.random(r), null);
            }
        }).committed());

        // Enough rows to flush and compact, then an index and a check built online over them.
        assertTrue(e.ddl(Ddl.createTable(BuildTest.ITEM)).committed());
        BuildTest.fill(e, 3000, 1, 2, 3);
        assertTrue(e.ddl(Ddl.addIndex("item", new IndexDef("item_n", List.of("n"), false))).committed());
        assertTrue(e.ddl(Ddl.addCheck("item", new CheckDef("small", "(< n 100)"))).committed());
        for (int i = 0; i < 60; i++) {
            assertTrue(EntityTest.commit(e, t -> {
                Ref<Chunk> c = chunks.get(r.nextInt(chunks.size()));
                t.embed(DocV1_.SPACE, c, VectorFileTest.random(r), null);
                t.embed("chunk", c.id(), "doc@v9", VectorFileTest.random(r), null);
            }).committed());
        }
        awaitIdle(d);
        BuildTest.assertExact(e, "item_n");
        VectorFileTest.check(e, "on wakes: ");
        for (String step : Step.NAMES) {
            assertTrue(d.wakes(step) > 1, step + " was woken by its work, not only as the shard opened");
        }
        assertTrue(e.shard().vectors().builds() == 3, "doc@v1, v2 and v9 built");

        // Idle, nothing is called: nothing polls.
        long[] calls = Step.NAMES.stream().mapToLong(d::calls).toArray();
        Thread.sleep(200);
        assertEquals(Arrays.stream(calls).boxed().toList(),
                Step.NAMES.stream().map(d::calls).toList(), "an idle shard calls no step");

        // A restart: what recovery leaves (the vector indexes to load and catch up, the log to flush) is woken once.
        open.remove(e);
        e.close();
        e = openOnWakes();
        d = drivers.getLast();
        awaitIdle(d);
        assertEquals(3, e.shard().vectors().loads());
        VectorFileTest.check(e, "after a restart on wakes: ");
        assertTrue(EntityTest.commit(e, t -> t.insert("item", Row.of("after", 5))).committed());
        awaitIdle(d);
        BuildTest.assertExact(e, "item_n");
    }
}
