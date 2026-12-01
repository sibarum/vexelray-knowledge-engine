package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Cites;
import dev.vexelray.knowledge.testkit.kb.Cites_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.DocV2_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.testkit.kb.Meta_;
import dev.vexelray.knowledge.vector.Scoring;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §8.4, the vector fuzzer on flat: random vectors in three spaces (float32 and int8 over a hierarchical
 * type, float16 over a type and an edge type), with zero vectors, duplicates and near ties, some entities without
 * one; random nearest searches over scans, filters, subtrees and traversals, in each mode, {@code k} from 1 past the
 * row count; similarity in filters and sorts. The oracle runs each search's input without it, through the engine
 * (whose rows the slice 2 and 3 fuzzers check), then scores each row's vector with the reference kernel and ranks
 * best first, ties by ID. Every flat path the chooser can force must give exactly that, score for score. An HNSW
 * path (§8.4) must agree on every row it returns, score and visibility, in order, give {@code k} whenever {@code k}
 * qualify, and find at least 95 % of the reference's rows over all its searches; one that falls back is flat, and exact.
 */
final class VectorFuzzTest {

    final List<ShardEngine> open = new ArrayList<>();
    final List<LocalDriver> drivers = new ArrayList<>();

    @AfterEach
    void close() {
        open.forEach(ShardEngine::close);
        for (LocalDriver d : drivers) {
            if (d.failure() != null) {
                throw new AssertionError("a step failed", d.failure());
            }
        }
    }

    static final float[] PALETTE = {-2, -1, -0.5f, 0, 0, 0.5f, 1, 1, 2};

    static float[] floats(Random r, int dims) {
        float[] f = new float[dims];
        boolean zero = r.nextInt(8) == 0;
        for (int i = 0; i < dims; i++) {
            f[i] = zero ? 0 : PALETTE[r.nextInt(PALETTE.length)];
        }
        return f;
    }

    static Vec vec(Random r, ElementType type, int dims) {
        return switch (type) {
            case FLOAT32 -> Vec.float32(floats(r, dims));
            case FLOAT16 -> Vec.float16Rounded(floats(r, dims));
            case INT8 -> {
                byte[] b = new byte[dims];
                boolean zero = r.nextInt(8) == 0;
                for (int i = 0; i < dims; i++) {
                    b[i] = zero ? 0 : (byte) (r.nextInt(7) - 3);
                }
                yield Vec.int8(r.nextBoolean() ? 0.01f : 0.02f, b);
            }
        };
    }

    /** One world: its documents, chunks and citations by ID. */
    record World(List<Ref<Doc>> docs, List<Ref<Chunk>> chunks, List<Ref<Cites>> cites) {
    }

    static World grow(ShardEngine e, Random r, int docs) {
        World w = new World(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (int i = 0; i < docs; i++) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                Ref<Doc> d = t.newRef(Doc_.TYPE);
                t.put(new Doc(d, "ABC".charAt(r.nextInt(3)) + "", r.nextBoolean() ? "x" : null));
                if (r.nextInt(5) < 3) {
                    t.embed(Meta_.SPACE_DOC, d, vec(r, ElementType.FLOAT16, 3), null);
                }
                w.docs().add(d);
                for (int k = r.nextInt(5); k > 0; k--) {
                    Ref<Chunk> c = t.newRef(Chunk_.TYPE);
                    t.put(new Chunk(c, d, "t" + r.nextInt(3), r.nextInt(6)));
                    t.embed(DocV1_.SPACE, c, vec(r, ElementType.FLOAT32, 4), null);
                    if (r.nextInt(5) < 3) {
                        t.embed(DocV2_.SPACE, c, vec(r, ElementType.INT8, 8), null);
                    }
                    w.chunks().add(c);
                }
                assertTrue(t.commit(CommitOptions.none()).committed());
            }
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = docs + docs / 2; i > 0; i--) {
                Ref<Cites> x = t.newRef(Cites_.TYPE);
                t.put(new Cites(x, w.docs().get(r.nextInt(docs)), w.docs().get(r.nextInt(docs)), "t" + r.nextInt(3)));
                if (r.nextInt(5) < 3) {
                    t.embed(Meta_.SPACE_CITES, x, vec(r, ElementType.FLOAT16, 3), null);
                }
                w.cites().add(x);
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        return w;
    }

    static String vec(Vec v) {
        return "(vec " + v.type().name().toLowerCase(java.util.Locale.ROOT) + " " + v.dims() + " \""
                + Base64.getEncoder().encodeToString(v.encoded()) + "\")";
    }

    /**
     * A search: its input, binding the searched entity as {@code c}; the table of {@code c}; the space as named and its
     * key; the mode, the query vector and k.
     */
    record Search(String input, String table, String space, String key, ScoreMode mode, Vec query, long k) {

        String rel() {
            return "(nearest " + input + " c " + space + " " + mode.text() + " " + vec(query) + " " + k + " s)";
        }
    }

    static Search search(Random r, World w) {
        Id doc = w.docs().get(r.nextInt(w.docs().size())).id();
        String title = "\"" + "ABC".charAt(r.nextInt(3)) + "\"";
        int kind = r.nextInt(8);
        String input = switch (kind) {
            case 0 -> "(scan chunk c)";
            case 1 -> "(filter (scan chunk c) (>= c.seq " + r.nextInt(6) + "))";
            case 2 -> "(under chunk c (id \"" + doc + "\"))";
            case 3 -> "(expand (filter (scan doc d) (= d.title " + title + ")) d kb (of) in - c inner)";
            case 4 -> "(scan doc c)";
            case 5 -> "(expand (scan doc d) d kb (cites) " + (r.nextBoolean() ? "out" : "both") + " - c inner)";
            case 6 -> "(filter (scan cites c) (!= c.title " + title + "))";
            default -> "(expand (scan doc d) d kb (cites) out c n inner)";
        };
        String table = kind < 4 ? "chunk" : kind < 6 ? "doc" : "cites";
        String key;
        String space;
        Vec q;
        if (table.equals("chunk")) {
            boolean v2 = r.nextBoolean();
            key = v2 ? "doc@v2" : "doc@v1";
            space = !v2 && r.nextBoolean() ? "doc" : key;          // doc@v1 is the default: by its base, too
            q = v2 ? vec(r, ElementType.INT8, 8) : vec(r, ElementType.FLOAT32, 4);
        } else {
            key = "meta@v1";
            space = key;
            q = vec(r, ElementType.FLOAT16, 3);
        }
        int rows = table.equals("chunk") ? w.chunks().size() : table.equals("doc") ? w.docs().size() : w.cites().size();
        long k = 1 + r.nextInt(rows + 2);
        return new Search(input, table, space, key, ScoreMode.values()[r.nextInt(4)], q, k);
    }

    /** The searched entities of a result, in its order, with scores if it has them: (id, score). */
    static List<List<Object>> ranked(QueryResult r) {
        int id = r.columns().indexOf("c.id");
        int score = r.columns().indexOf("s.score");
        List<List<Object>> out = new ArrayList<>();
        for (int i = 0; i < r.rows().size(); i++) {
            Object c = id < 0 ? r.ids().get(i) : r.rows().get(i).get(id);
            out.add(score < 0 ? List.of(c) : java.util.Arrays.asList(c, r.rows().get(i).get(score)));
        }
        return out;
    }

    /** The reference: each input row's vector scored by the reference kernel, best first, ties by ID, all of them. */
    static List<List<Object>> oracle(Txn t, Search s) {
        QueryResult in = t.query(IrText.parseRel(s.input()));
        record Scored(Id id, float score) {
        }
        List<Scored> all = new ArrayList<>();
        for (List<Object> row : ranked(in)) {
            Id id = (Id) row.getFirst();
            Embedded v = t.vector(s.table(), id, s.key()).orElse(null);
            if (v == null) {
                continue;
            }
            float score = Scoring.score(s.mode(), v.vec(), s.query());
            if (!Float.isNaN(score)) {
                all.add(new Scored(id, score));
            }
        }
        all.sort((a, b) -> a.score() != b.score() ? (Scoring.better(s.mode(), a.score(), b.score()) ? -1 : 1)
                : a.id().compareTo(b.id()));
        List<List<Object>> out = new ArrayList<>();
        for (Scored x : all) {
            out.add(List.of(x.id(), (double) x.score()));
        }
        return out;
    }

    @Test
    void everyPathRanksAsTheReference() throws java.io.IOException {
        int worlds = 3;
        int searches = 600;
        Map<String, Integer> seen = new TreeMap<>();
        long hnswWanted = 0;
        long hnswFound = 0;
        for (int g = 0; g < worlds; g++) {
            LocalDriver driver = new LocalDriver();
            drivers.add(driver);
            ShardEngine e = ShardEngine.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
            open.add(e);
            assertTrue(e.register(KbSchema.INSTANCE).committed());
            assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.DEFAULT)).committed());
            Random r = new Random(404 + g);
            World w = grow(e, r, 6 + 5 * g);
            for (int n = 0; n < searches / worlds; n++) {
                Search s = search(r, w);
                String text = s.rel();
                List<List<Object>> all;
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    all = oracle(t, s);
                }
                List<List<Object>> want = all.subList(0, (int) Math.min(s.k(), all.size()));
                int[] candidates = {1};
                for (int k = 0; k < candidates[0]; k++) {
                    int choice = k;
                    Planner.Chooser chooser = cs -> {
                        candidates[0] = Math.max(candidates[0], cs.size());
                        return choice;
                    };
                    try (Txn t = e.begin(TxnOptions.snapshot(), chooser)) {
                        String plan = t.explain(IrText.parseRel(text)).toString();
                        QueryResult got = t.query(IrText.parseRel(text));
                        String audit = got.audit().vectors().getFirst();
                        if (plan.contains(" hnsw ") && !audit.contains("fell back")) {
                            List<List<Object>> rows = ranked(got);
                            assertEquals(want.size(), rows.size(), "k whenever k qualify: " + text + "\n" + plan);
                            assertTrue(all.containsAll(rows), "a row not as the snapshot has it: " + text + "\n" + plan);
                            List<List<Object>> sorted = new ArrayList<>(rows);
                            sorted.sort(java.util.Comparator.comparingInt(all::indexOf));
                            assertEquals(sorted, rows, "best first, ties by ID: " + text);
                            hnswWanted += want.size();
                            hnswFound += rows.stream().filter(want::contains).count();
                            seen.merge("hnsw", 1, Integer::sum);
                        } else {
                            assertEquals(want, ranked(got), text + "\n" + plan + audit);
                            seen.merge(audit.contains("fell back") ? "fell back" : plan.contains("flat space")
                                    ? "flat space" : "flat input", 1, Integer::sum);
                        }
                        seen.merge(s.mode().text(), 1, Integer::sum);
                        seen.merge(s.key() + (s.space().equals(s.key()) ? "" : " by base"), 1, Integer::sum);
                        seen.merge(got.rows().size() < s.k() ? "fewer than k" : "k", 1, Integer::sum);
                    }
                }
            }
            similarity(e, r);
        }
        assertTrue(hnswFound >= 0.95 * hnswWanted, "HNSW recall " + hnswFound + " of " + hnswWanted);
        System.out.println("vector fuzzer: " + seen + ", HNSW found " + hnswFound + " of " + hnswWanted);
        for (String what : List.of("flat space", "flat input", "hnsw", "dot", "cosine", "l2", "l2_unit", "doc@v1",
                "doc@v1 by base", "doc@v2", "meta@v1", "fewer than k", "k")) {
            assertTrue(seen.getOrDefault(what, 0) >= 10, what + " too rarely: " + seen);
        }
    }

    /** Similarity in a filter and in a sort, against the reference over every chunk. */
    static void similarity(ShardEngine e, Random r) {
        for (int n = 0; n < 60; n++) {
            boolean v2 = r.nextBoolean();
            String key = v2 ? "doc@v2" : "doc@v1";
            Vec q = v2 ? vec(r, ElementType.INT8, 8) : vec(r, ElementType.FLOAT32, 4);
            ScoreMode mode = ScoreMode.values()[r.nextInt(4)];
            String sim = "(similarity " + mode.text() + " " + key + " c " + vec(q) + ")";
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                Map<Id, Double> scores = new TreeMap<>();
                List<Id> all = new ArrayList<>();
                for (List<Object> row : ranked(t.query(IrText.parseRel("(scan chunk c)")))) {
                    Id id = (Id) row.getFirst();
                    all.add(id);
                    Embedded v = t.vector("chunk", id, key).orElse(null);
                    float f = v == null ? Float.NaN : Scoring.score(mode, v.vec(), q);
                    scores.put(id, Float.isNaN(f) ? null : (double) f);
                }
                double cut = scores.values().stream().filter(java.util.Objects::nonNull).mapToDouble(x -> x)
                        .average().orElse(0);
                List<List<Object>> filtered = new ArrayList<>();
                for (Id id : all) {
                    if (scores.get(id) != null && scores.get(id) > cut) {
                        filtered.add(List.of(id));
                    }
                }
                String f = "(filter (scan chunk c) (> " + sim + " (float8 " + cut + ")))";
                assertEquals(filtered, ranked(t.query(IrText.parseRel(f))), f);
                // Sorted descending, ties by ID: nulls last.
                List<Id> sorted = new ArrayList<>(all);
                Comparator<Id> bySim = Comparator.comparing(scores::get, Comparator.nullsFirst(Comparator.naturalOrder()));
                sorted.sort(bySim.reversed().thenComparing(Comparator.naturalOrder()));
                String s = "(sort (scan chunk c) (desc " + sim + ") (asc c.id))";
                assertEquals(sorted.stream().map(id -> List.<Object>of(id)).toList(),
                        ranked(t.query(IrText.parseRel(s))), s);
            }
        }
    }
}
