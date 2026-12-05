package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.time.Entropy;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §8.2, as decided 2026-12-01 (architecture.md §17 Q24): recall@10 of each HNSW metric, for each element
 * type, at 128 dimensions, against the exact ranking, at the default parameters (M 16, efConstruction 200, ef
 * max(2k, 128)): at least 0.95 on <em>embedding-like</em> data, points from 50 Gaussian clusters in a 16-dimensional
 * latent space, projected to 128 dimensions, with noise. With filters of selectivity 50 %, 5 % and 0.1 %, a search
 * gives {@code k} whenever {@code k} qualify.
 *
 * <p>Data with no structure, isotropic Gaussian blobs and the uniform cube in all 128 dimensions, is the worst case
 * for any approximate index: a query's neighbours are barely nearer than the rest, and high recall needs a search
 * that visits most of the data. It is a stress case, measured with {@code -Dhnsw.stress=true} and recorded in the
 * plan, not held to the bar. The vector count is 5,000; {@code -Dhnsw.n=20000} runs the plan's size.
 */
final class HnswRecallTest {

    static final int DIMS = 128;
    static final int LATENT = 16;
    static final int K = 10;
    static final Timestamp TS = Timestamp.ofMicros(1);

    /** The kinds of data: the bar's, and the stress cases'. */
    enum Data { EMBEDDING_LIKE, ISOTROPIC_CLUSTERED, UNIFORM }

    static Vec as(ElementType type, float[] f) {
        return switch (type) {
            case FLOAT32 -> Vec.float32(f);
            case FLOAT16 -> Vec.float16Rounded(f);
            case INT8 -> {
                float max = 0;
                for (float x : f) {
                    max = Math.max(max, Math.abs(x));
                }
                float scale = max == 0 ? 1 : max / 127;
                byte[] b = new byte[f.length];
                for (int i = 0; i < f.length; i++) {
                    b[i] = (byte) Math.round(f[i] / scale);
                }
                yield Vec.int8(scale, b);
            }
        };
    }

    /** A source of points of one kind: its clusters and projection fixed, so data and queries come from one model. */
    static final class Source {
        final Data data;
        final float[][] centres;
        final float[][] projection = new float[DIMS][LATENT];

        Source(Random r, Data data) {
            this.data = data;
            int dims = data == Data.EMBEDDING_LIKE ? LATENT : DIMS;
            centres = new float[50][dims];
            for (float[] c : centres) {
                for (int i = 0; i < dims; i++) {
                    c[i] = (float) r.nextGaussian() * (data == Data.EMBEDDING_LIKE ? 2 : 1);
                }
            }
            for (float[] p : projection) {
                for (int i = 0; i < LATENT; i++) {
                    p[i] = (float) r.nextGaussian() / 4;
                }
            }
        }

        List<float[]> points(Random r, int n) {
            List<float[]> out = new ArrayList<>(n);
            for (int j = 0; j < n; j++) {
                float[] f = new float[DIMS];
                float[] c = centres[r.nextInt(centres.length)];
                switch (data) {
                    case EMBEDDING_LIKE -> {
                        float[] z = new float[LATENT];
                        for (int i = 0; i < LATENT; i++) {
                            z[i] = c[i] + 0.5f * (float) r.nextGaussian();
                        }
                        for (int d = 0; d < DIMS; d++) {
                            float s = 0;
                            for (int i = 0; i < LATENT; i++) {
                                s += projection[d][i] * z[i];
                            }
                            f[d] = s + 0.05f * (float) r.nextGaussian();
                        }
                    }
                    case ISOTROPIC_CLUSTERED -> {
                        for (int i = 0; i < DIMS; i++) {
                            f[i] = c[i] + 0.3f * (float) r.nextGaussian();
                        }
                    }
                    case UNIFORM -> {
                        for (int i = 0; i < DIMS; i++) {
                            f[i] = 2 * r.nextFloat() - 1;
                        }
                    }
                }
                out.add(f);
            }
            return out;
        }
    }

    static Id id(int j) {
        return Id.of(1, 1, 0, j);
    }

    /** The exact best {@code k} of {@code data} that {@code accept} takes, ties by position (the ID's order). */
    static List<Id> exact(List<Vec> data, Vec q, ScoreMode mode, int k, Predicate<Integer> accept) {
        float[] s = new float[data.size()];
        List<Integer> idx = new ArrayList<>();
        for (int j = 0; j < data.size(); j++) {
            if (accept.test(j)) {
                s[j] = Scoring.score(mode, data.get(j), q);
                if (!Float.isNaN(s[j])) {
                    idx.add(j);
                }
            }
        }
        idx.sort((a, b) -> s[a] != s[b] ? (Scoring.better(mode, s[a], s[b]) ? -1 : 1) : Integer.compare(a, b));
        List<Id> out = new ArrayList<>();
        for (int j = 0; j < k && j < idx.size(); j++) {
            out.add(id(idx.get(j)));
        }
        return out;
    }

    /** A graph of {@code data} at the default parameters, loaded as the engine loads one. */
    static HnswGraph build(ScoreMode metric, List<Vec> data) {
        HnswGraph g = new HnswGraph(metric, DIMS, 16, 200, Entropy.seeded(7));
        List<NearestIndex.Version> versions = new ArrayList<>();
        for (int j = 0; j < data.size(); j++) {
            versions.add(new NearestIndex.Version(id(j), data.get(j), TS));
        }
        g.load(versions);
        return g;
    }

    @Test
    void recallAtTenIsAtLeastNinetyFivePercentAndFiltersKeepK() {
        int n = Integer.getInteger("hnsw.n", 5_000);
        int ef = Integer.getInteger("hnsw.ef", dev.vexelray.knowledge.api.EmbeddingDef.Hnsw.ef(K));
        boolean stress = Boolean.getBoolean("hnsw.stress");
        int queries = 40;
        List<String> table = new ArrayList<>();
        double worst = 1;
        for (Data kind : stress ? Data.values() : new Data[] {Data.EMBEDDING_LIKE}) {
            Random r = new Random(kind.ordinal() + 1);
            Source source = new Source(r, kind);
            List<float[]> points = source.points(r, n);
            List<float[]> asked = source.points(r, queries);
            for (ElementType type : ElementType.values()) {
                List<Vec> data = points.stream().map(f -> as(type, f)).toList();
                for (ScoreMode metric : ScoreMode.values()) {
                    long t0 = System.nanoTime();
                    HnswGraph g = build(metric, data);
                    long built = (System.nanoTime() - t0) / 1_000_000;
                    double recall = 0;
                    for (float[] f : asked) {
                        Vec q = as(type, f);
                        Set<Id> want = new HashSet<>(exact(data, q, metric, K, j -> true));
                        List<Id> got = g.search(q, ef, K, TS, id -> true).ids();
                        assertEquals(K, got.size());
                        recall += got.stream().filter(want::contains).count() / (double) K;
                    }
                    recall /= queries;
                    if (kind == Data.EMBEDDING_LIKE) {
                        worst = Math.min(worst, recall);
                    }
                    table.add(String.format("n %d ef %d %s %s %s: recall %.3f, built in %d ms", n, ef, kind, type,
                            metric, recall, built));
                    // Filters: k whenever k qualify, the qualifying ones only.
                    for (int every : new int[] {2, 20, 1000}) {
                        for (float[] f : asked.subList(0, 5)) {
                            Vec q = as(type, f);
                            int mod = every;
                            List<Id> want = exact(data, q, metric, K, j -> j % mod == 0);
                            List<Id> got = g.search(q, ef, K, TS, id -> id.sequence() % mod == 0).ids();
                            assertTrue(got.stream().allMatch(id -> id.sequence() % mod == 0));
                            assertEquals(Math.min(K, want.size()), got.size(), "selectivity 1/" + every + " "
                                    + metric);
                        }
                    }
                }
            }
        }
        table.forEach(System.out::println);
        assertTrue(worst >= 0.95, "recall@10 below 0.95 on embedding-like data:\n" + String.join("\n", table));
    }

    @Test
    void versionsAreSeenOnlyAtTheirSnapshots() {
        HnswGraph g = new HnswGraph(ScoreMode.L2, 2, 4, 8, Entropy.seeded(1));
        Timestamp t1 = Timestamp.ofMicros(10);
        Timestamp t2 = Timestamp.ofMicros(20);
        Timestamp t3 = Timestamp.ofMicros(30);
        g.put(id(1), Vec.float32(0, 0), t1);
        g.put(id(2), Vec.float32(5, 5), t1);
        g.put(id(1), Vec.float32(9, 9), t2);                 // moved away
        g.remove(id(2), t3);
        Vec q = Vec.float32(0, 0);
        assertEquals(List.of(), g.search(q, 4, 2, Timestamp.ofMicros(9), id -> true).ids(), "before anything");
        assertEquals(List.of(id(1), id(2)), g.search(q, 4, 2, t1, id -> true).ids());
        assertEquals(List.of(id(2), id(1)), g.search(q, 4, 2, t2, id -> true).ids(), "id 1's new version");
        assertEquals(List.of(id(1)), g.search(q, 4, 2, t3, id -> true).ids(), "id 2 deleted");
        assertEquals(3, g.size());
        assertEquals(2, g.dead());
        HnswGraph r = g.rebuilt(t2, Entropy.seeded(1));      // what ended at or before t2 is gone
        assertEquals(2, r.size());
        assertEquals(List.of(id(2), id(1)), r.search(q, 4, 2, t2, id -> true).ids());
        assertEquals(List.of(id(2)), r.search(q, 4, 2, t1, id -> true).ids(),
                "id 1's first version ended at the horizon");
        // A rebuild is due when more than half the nodes ended where no snapshot can see them, and not before.
        HnswGraph big = new HnswGraph(ScoreMode.L2, 2, 4, 8, Entropy.seeded(1));
        for (int j = 0; j < 100; j++) {
            big.put(id(j), Vec.float32(j, 0), t1);
        }
        for (int j = 0; j < 100; j++) {
            big.put(id(j), Vec.float32(j, 1), t2);
        }
        assertEquals(100, big.dead());
        assertTrue(!big.needsRebuild(t1), "the old versions are still visible at t1");
        assertTrue(!big.needsRebuild(t2), "100 of 200 is not more than half");
        big.put(id(0), Vec.float32(0, 2), t3);
        assertTrue(big.needsRebuild(t3));
        HnswGraph smaller = big.rebuilt(t3, Entropy.seeded(1));
        assertEquals(100, smaller.size());
        assertTrue(!smaller.needsRebuild(t3), "and not due again at once");
        // A zero vector has no direction: a cosine graph does not place it, but reports it apart, as the snapshot
        // has it and the filter takes it, for a query in another mode, which may score it, to score.
        HnswGraph c = new HnswGraph(ScoreMode.COSINE, 2, 4, 8, Entropy.seeded(1));
        c.put(id(1), Vec.float32(0, 0), t1);
        assertEquals(new NearestIndex.Found(List.of(), 1, true, List.of(id(1))),
                c.search(Vec.float32(1, 1), 4, 2, t1, id -> true), "a graph of zero vectors only");
        c.put(id(2), Vec.float32(1, 0), t1);
        c.put(id(3), Vec.float32(0, 0), t1);
        assertEquals(List.of(id(2)), c.search(Vec.float32(1, 1), 4, 2, t1, id -> true).ids());
        assertEquals(List.of(id(1), id(3)), c.search(Vec.float32(1, 1), 4, 2, t1, id -> true).unplaced());
        assertEquals(List.of(), c.search(Vec.float32(0, 0), 4, 2, t1, id -> true).ids());
        assertEquals(new NearestIndex.Found(List.of(), 0, true), c.search(Vec.float32(0, 0), 4, 2, t1, id -> true),
                "a zero query: no direction, no order, nothing apart");
        c.put(id(3), Vec.float32(0, 1), t2);                       // placed from t2
        assertEquals(List.of(id(1), id(3)), c.search(Vec.float32(1, 1), 4, 2, t1, id -> true).unplaced());
        assertEquals(List.of(id(1)), c.search(Vec.float32(1, 1), 4, 2, t2, id -> true).unplaced());
        assertEquals(List.of(id(3), id(2)), c.search(Vec.float32(0, 1), 4, 2, t2, id -> true).ids());
        c.put(id(4), Vec.float32(0, 0), t3);
        assertEquals(List.of(id(1), id(4)), c.rebuilt(t1, Entropy.seeded(2))
                .search(Vec.float32(1, 1), 4, 2, t3, id -> true).unplaced(), "kept by a rebuild");
    }
}
