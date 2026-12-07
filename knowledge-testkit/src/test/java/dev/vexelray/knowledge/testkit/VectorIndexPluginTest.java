package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.time.Entropy;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.vector.NearestIndex;
import dev.vexelray.knowledge.vector.Scoring;
import dev.vexelray.knowledge.vector.VectorIndexPlugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Architecture.md §10 and §17 Q25, level 1: a vector index kind supplied as code. A plugin registered with the shard
 * is checked against declarations, builds its index from the rows, is kept current and searched like HNSW, and is
 * named by EXPLAIN and the audit; a declared kind the shard has no plugin for is refused, and an engine opened without
 * the plugin a stored space names searches it flat.
 */
final class VectorIndexPluginTest {

    /** An index of its own: every version in a list, a search scoring each visible one exactly in its metric. */
    static final class ExactIndex implements NearestIndex {

        private record Entry(Id id, Vec vec, Timestamp from, Timestamp[] until) {
        }

        private final ScoreMode metric;
        private final List<Entry> entries = new ArrayList<>();

        ExactIndex(ScoreMode metric) {
            this.metric = metric;
        }

        @Override
        public void load(List<Version> versions) {
            versions.forEach(v -> put(v.id(), v.vec(), v.from()));
        }

        @Override
        public void put(Id id, Vec v, Timestamp from) {
            remove(id, from);
            entries.add(new Entry(id, v, from, new Timestamp[1]));
        }

        @Override
        public void remove(Id id, Timestamp at) {
            for (Entry e : entries) {
                if (e.id().equals(id) && e.until()[0] == null) {
                    e.until()[0] = at;
                }
            }
        }

        @Override
        public Found search(Vec query, int beam, Timestamp at, Predicate<Id> accept) {
            List<Entry> seen = new ArrayList<>();
            for (Entry e : entries) {
                if (e.from().compareTo(at) <= 0 && (e.until()[0] == null || e.until()[0].compareTo(at) > 0)
                        && !Float.isNaN(Scoring.score(metric, e.vec(), query)) && accept.test(e.id())) {
                    seen.add(e);
                }
            }
            seen.sort(Comparator.<Entry>comparingDouble(e -> metric.similarity()
                    ? -Scoring.score(metric, e.vec(), query) : Scoring.score(metric, e.vec(), query))
                    .thenComparing(Entry::id));
            return new Found(seen.stream().limit(beam).map(Entry::id).toList(), entries.size(), true);
        }

        @Override
        public boolean needsRebuild(Timestamp horizon) {
            return false;
        }

        @Override
        public NearestIndex rebuilt(Timestamp horizon, Entropy entropy) {
            return this;
        }
    }

    /** Its kind is {@code exact}; it takes one parameter, {@code limit}, a positive integer. */
    static final VectorIndexPlugin EXACT = new VectorIndexPlugin() {
        @Override
        public String kind() {
            return "exact";
        }

        @Override
        public List<String> validate(EmbeddingDef space, EmbeddingDef.VectorIndex index) {
            List<String> out = new ArrayList<>();
            for (String p : index.params().keySet()) {
                if (!p.equals("limit")) {
                    out.add("exact has no parameter " + p);
                }
            }
            try {
                if (index.intParam("limit", 1) < 1) {
                    out.add("exact limit is at least 1");
                }
            } catch (IllegalArgumentException e) {
                out.add(e.getMessage());
            }
            return out;
        }

        @Override
        public int beam(EmbeddingDef.VectorIndex index, long want) {
            return (int) Math.min(Integer.MAX_VALUE, want);
        }

        @Override
        public long cost(EmbeddingDef.VectorIndex index, long want) {
            return 10;
        }

        @Override
        public NearestIndex create(EmbeddingDef space, EmbeddingDef.VectorIndex index, Entropy entropy) {
            return new ExactIndex(index.metric());
        }
    };

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    final List<Ref<Chunk>> c = new ArrayList<>();

    @AfterEach
    void close() {
        open.forEach(Engine::close);
    }

    Engine open(ShardSettings settings) throws IOException {
        Engine e = Hosts.open(io, settings, new LocalDriver());
        open.add(e);
        assertTrue(e.register(KbSchema.INSTANCE).committed());
        return e;
    }

    static EmbeddingDef space(EmbeddingDef.VectorIndex index) {
        return new EmbeddingDef("doc@x1", List.of("chunk"), List.of(), ElementType.FLOAT32, 4, false, List.of(index),
                null, EmbeddingState.BUILDING);
    }

    static final Vec Q = Vec.float32(1, 0, 0, 0);
    static final String NEAREST = "(nearest (scan chunk c) c doc@x1 l2 (vec float32 4 \""
            + Base64.getEncoder().encodeToString(Q.encoded()) + "\") 3 s)";

    List<Integer> chunks(QueryResult r) {
        int column = r.columns().indexOf("c.id");
        return r.rows().stream().map(x -> c.indexOf(Ref.of((Id) x.get(column)))).toList();
    }

    @Test
    void aPluginsIndexIsDeclaredBuiltKeptAndSearched() throws IOException {
        Engine e = open(EngineTest.SETTINGS.withVectorIndexes(EXACT));
        // Declarations are checked by the plugin of their kind, or refused for having none.
        String v = assertThrows(EngineException.class, () -> e.ddl(Ddl.createEmbedding(space(
                new EmbeddingDef.VectorIndex("nosuch", ScoreMode.L2, Map.of()))))).getMessage();
        assertTrue(v.contains("no vector index plugin of kind nosuch; this shard has [exact, hnsw]"), v);
        v = assertThrows(EngineException.class, () -> e.ddl(Ddl.createEmbedding(space(
                new EmbeddingDef.VectorIndex("exact", ScoreMode.L2, Map.of("limit", "0")))))).getMessage();
        assertTrue(v.contains("exact limit is at least 1"), v);
        v = assertThrows(EngineException.class, () -> e.ddl(Ddl.createEmbedding(space(
                new EmbeddingDef.VectorIndex("hnsw", ScoreMode.L2, Map.of("m", "1")))))).getMessage();
        assertTrue(v.contains("HNSW m is 2 to 128, not 1"), v);
        assertTrue(e.ddl(Ddl.createEmbedding(space(new EmbeddingDef.VectorIndex("exact", ScoreMode.L2,
                Map.of("limit", "5"))))).committed());
        assertEquals(Map.of("limit", "5"), e.embedding("doc@x1").orElseThrow().indexes().getFirst().params());
        c.add(null);
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Ref<Doc> d = t.newRef(Doc_.TYPE);
            t.put(new Doc(d, "Rudders", null));
            for (int i = 1; i <= 6; i++) {
                Ref<Chunk> ref = t.newRef(Chunk_.TYPE);
                c.add(ref);
                t.put(new Chunk(ref, d, "chunk", i));
                t.embed(DocV1_.SPACE, ref, Vec.float32(i, 0, 0, 0), null);
                t.embed("chunk", ref.id(), "doc@x1", Vec.float32(i, 0, 0, 0), null);
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        // Built and kept by the vector step, chosen by its cost, named by its plugin.
        for (int i = 0; i < 1000; i++) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                QueryResult r = t.query(IrText.parseRel(NEAREST));
                if (r.audit().vectors().getFirst().contains("fell back")) {
                    continue;                                       // the step has not built it yet
                }
                assertTrue(t.explain(IrText.parseRel(NEAREST)).toString().startsWith(
                        "nearest c doc@x1 l2 k 3 by exact l2 beam 3 as s  [cost 10]"),
                        t.explain(IrText.parseRel(NEAREST)).toString());
                assertEquals(List.of(1, 2, 3), chunks(r));
                assertTrue(r.audit().vectors().getFirst().startsWith("doc@x1 l2 exact l2 beam 3: "),
                        r.audit().vectors().toString());
                break;
            }
        }
        // A change goes through it like any other.
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.embed("chunk", c.get(6).id(), "doc@x1", Vec.float32(1, 0, 0, 0), null);
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        try (Txn t = e.begin(TxnOptions.snapshot()); Txn flat = Hosts.inProcess(e).begin(TxnOptions.snapshot(), cs -> 0)) {
            QueryResult r = t.query(IrText.parseRel(NEAREST));
            assertEquals(flat.query(IrText.parseRel(NEAREST)).rows(), r.rows());
            assertEquals(List.of(1, 6, 2), chunks(r));
        }
        // An engine without the plugin: the stored space stays, and is searched flat.
        e.close();
        open.clear();
        Engine without = open(EngineTest.SETTINGS);
        assertEquals("exact", without.embedding("doc@x1").orElseThrow().indexes().getFirst().kind());
        try (Txn t = without.begin(TxnOptions.snapshot())) {
            assertTrue(t.explain(IrText.parseRel(NEAREST)).toString().startsWith("nearest c doc@x1 l2 k 3 by flat input"),
                    t.explain(IrText.parseRel(NEAREST)).toString());
            assertEquals(List.of(1, 6, 2), chunks(t.query(IrText.parseRel(NEAREST))));
        }
    }
}
