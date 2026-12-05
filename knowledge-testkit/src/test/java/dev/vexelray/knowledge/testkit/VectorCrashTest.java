package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.txn.CheckpointPolicy;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §8.3: slice 1's crash suite with vector rows and checkpointing indexes. A shard on a
 * {@link FaultyFileIO} runs transactions that insert chunks with their vectors, re-embed them, remove and delete them,
 * while its vector step checkpoints every few changes and its flusher lets the log go behind; it crashes at a random
 * write or force, and power returns with a random part of what was not forced. After recovery every acknowledged
 * insert is there, and each graph, loaded from its file and caught up from the log or rebuilt from the rows, holds
 * exactly the vectors the rows hold and searches as flat does.
 */
final class VectorCrashTest {

    record Pending(Ref<Chunk> inserted, CompletableFuture<Outcome> outcome) {
    }

    static Vec random(Random r) {
        return Vec.float32((float) r.nextGaussian(), (float) r.nextGaussian(), (float) r.nextGaussian(),
                1 + r.nextFloat());
    }

    /** One random transaction; empty if refused at once (a chunk deleted in this view). */
    static Pending submit(ShardEngine e, Random r, List<Ref<Chunk>> known, Ref<Doc> doc, Set<Id> deleted) {
        Txn t = e.begin(TxnOptions.snapshot());
        try {
            Ref<Chunk> inserted = null;
            int action = r.nextInt(10);
            Ref<Chunk> some = known.get(r.nextInt(known.size()));
            boolean v9 = e.embedding("doc@v9").isPresent();
            if (action < 4) {
                inserted = t.newRef(Chunk_.TYPE);
                t.put(new Chunk(inserted, doc, "chunk", r.nextInt(100)));
                t.embed(DocV1_.SPACE, inserted, random(r), null);
                if (v9 && r.nextBoolean()) {
                    t.embed("chunk", inserted.id(), "doc@v9", random(r), null);
                }
            } else if (action < 7) {
                t.embed(DocV1_.SPACE, some, random(r), null);
                if (v9) {
                    t.embed("chunk", some.id(), "doc@v9", random(r), null);
                }
            } else if (action < 9) {
                if (v9) {
                    t.unembed("chunk", some.id(), "doc@v9");
                } else {
                    t.embed(DocV1_.SPACE, some, random(r), null);
                }
            } else {
                deleted.add(some.id());
                t.delete(some);
            }
            return new Pending(inserted, t.commitAsync(CommitOptions.none()));
        } catch (EngineException refused) {
            t.close();
            return null;
        }
    }

    @Test
    void afterACrashTheIndexesHoldExactlyTheCommittedVectors() throws Exception {
        int runs = Integer.getInteger("knowledge.crash.vector.runs", 30);
        int crashed = 0;
        int loads = 0;
        int builds = 0;
        for (int seed = 0; seed < runs; seed++) {
            Random r = new Random(seed);
            ShardSettings settings = EngineTest.SETTINGS.with(new CheckpointPolicy(1 + r.nextInt(30), Long.MAX_VALUE));
            FaultyFileIO io = new FaultyFileIO();
            List<Ref<Chunk>> known = new ArrayList<>();
            Ref<Doc>[] doc = new Ref[1];
            boolean late = r.nextBoolean();                     // doc@v9 created, built and saved in the crash
            try (ShardEngine setup = ShardEngine.open(io, settings, new LocalDriver())) {
                assertTrue(setup.register(KbSchema.INSTANCE).committed());
                if (!late) {
                    assertTrue(setup.ddl(Ddl.createEmbedding(VectorFileTest.V9)).committed());
                }
                assertTrue(EntityTest.commit(setup, t -> {
                    doc[0] = t.newRef(Doc_.TYPE);
                    t.put(new Doc(doc[0], "Rudders", null));
                    for (int i = 0; i < 10; i++) {
                        Ref<Chunk> c = t.newRef(Chunk_.TYPE);
                        known.add(c);
                        t.put(new Chunk(c, doc[0], "chunk", i));
                        t.embed(DocV1_.SPACE, c, random(r), null);
                        if (!late) {
                            t.embed("chunk", c.id(), "doc@v9", random(r), null);
                        }
                    }
                }).committed());
            }
            ManualDriver d = new ManualDriver();
            ShardEngine e = ShardEngine.open(io, settings, d);
            io.crashAfter(1 + r.nextInt(r.nextBoolean() ? 60 : 600));
            CompletableFuture<Outcome> ddl = late
                    ? CompletableFuture.supplyAsync(() -> e.ddl(Ddl.createEmbedding(VectorFileTest.V9)))
                    : CompletableFuture.completedFuture(null);
            List<Pending> pending = new ArrayList<>();
            Set<Id> acked = new HashSet<>();
            Set<Id> deleted = new HashSet<>();
            try {
                for (int step = 0; step < 400 && !io.crashed(); step++) {
                    if (r.nextInt(3) > 0 && pending.size() < 4) {
                        Pending p = submit(e, r, known, doc[0], deleted);
                        if (p != null) {
                            pending.add(p);
                            if (p.inserted() != null) {
                                known.add(p.inserted());
                            }
                        }
                    } else {
                        d.stepAll();
                        for (var it = pending.iterator(); it.hasNext(); ) {
                            Pending p = it.next();
                            if (p.outcome().isDone()) {
                                it.remove();
                                if (p.inserted() != null && !p.outcome().isCompletedExceptionally()
                                        && p.outcome().join().committed()) {
                                    acked.add(p.inserted().id());
                                }
                            }
                        }
                    }
                }
            } catch (RuntimeException failed) {
                assertTrue(io.crashed(), "a failure without a crash: " + failed);
            }
            crashed += io.crashed() ? 1 : 0;
            io.restart(EngineCrashTest.survival(r));        // power cut, crashed or not
            LocalDriver ld = new LocalDriver();
            String what = "seed " + seed + ": ";
            try (ShardEngine again = ShardEngine.open(io, settings, ld)) {
                awaitIndexes(again, what);
                try (Txn t = again.begin(TxnOptions.snapshot())) {
                    Set<Id> chunks = EntityCrashTest.ids(t, "chunk");
                    for (Id id : acked) {
                        assertTrue(deleted.contains(id) || chunks.contains(id), what + "an acknowledged insert lost");
                    }
                }
                VectorFileTest.check(again, what);
                loads += again.shard().vectors().loads();
                builds += again.shard().vectors().builds();
            }
            if (ld.failure() != null) {
                throw new AssertionError("a step failed after recovery, seed " + seed, ld.failure());
            }
            ddl.cancel(true);
        }
        assertTrue(crashed > runs / 2, "too few runs crashed: " + crashed);
        assertTrue(loads > 0, "no recovered run loaded an index from its file");
        assertTrue(builds > 0, "no recovered run rebuilt an index");
    }

    /** Waits until every graph is ready and has taken every pending change. */
    static void awaitIndexes(ShardEngine e, String what) throws InterruptedException {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (true) {
            boolean ready = true;
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (String[] g : new String[][] {{"doc@v1", "COSINE"}, {"doc@v9", "L2"}, {"doc@v9", "DOT"}}) {
                    ready &= e.embedding(g[0]).isEmpty()
                            || e.shard().vectors().visible(g[0], "chunk", ScoreMode.valueOf(g[1]),
                                    t.snapshot()) != null;
                }
            }
            if (ready) {
                return;
            }
            assertTrue(System.nanoTime() < deadline, what + "the indexes did not catch up after recovery");
            Thread.sleep(5);
        }
    }
}
