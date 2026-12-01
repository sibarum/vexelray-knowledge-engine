import java.util.*;
import java.util.stream.IntStream;

/**
 * Search-side cost of E8 codes, and a two-tier (scan, then rerank) layout. Uses E8Bench.java from the same directory
 * (multi-file source launch).
 *
 * Tier 1: each 8-dim block as a 16-bit index into the 56881-point E8 codebook (≈ 2 bits/dim). Scoring a vector is one
 * lookup per block into a 455 KB table of doubled lattice coordinates (int8), then 8 multiply-adds.
 * Tier 2: the residual u − tier1, coded the same way with its own scale (another ≈ 2 bits/dim; the same table).
 * Both tiers are read with RaBitQ's corrected estimator (two floats per vector per tier).
 *
 * Usage: java -Xmx14g E8Search.java path/to/glove.6B.zip 100 300
 */
public class E8Search {
    static int D, B, n;
    static volatile double sink;

    public static void main(String[] args) throws Exception {
        E8Bench.checkLattice();
        for (int i = 1; i < args.length; i++) run(E8Bench.glove(args[0], Integer.parseInt(args[i]), 1000));
    }

    static void run(E8Bench.Dataset ds) {
        int raw = ds.base()[0].length;
        D = (raw + 7) / 8 * 8;
        E8Bench.D = D;
        B = D / 8;
        double[] mean = new double[raw];
        for (float[] v : ds.base()) for (int i = 0; i < raw; i++) mean[i] += v[i];
        for (int i = 0; i < raw; i++) mean[i] /= ds.base().length;
        double[][] base = E8Bench.prepare(ds.base(), mean, D, 99), queries = E8Bench.prepare(ds.queries(), mean, D, 99);
        n = base.length;
        int nq = queries.length;
        double[] rms = new double[n], norm2 = new double[n];
        double[][] u = new double[n][D];
        for (int j = 0; j < n; j++) {
            norm2[j] = E8Bench.d2(base[j], new double[D]);
            rms[j] = Math.sqrt(norm2[j] / D);
            for (int i = 0; i < D; i++) u[j][i] = base[j][i] / rms[j];
        }
        int[] sampleIdx = new SplittableRandom(5).ints(2000, 0, n).toArray();
        int[][] exact = E8Bench.topK(base, norm2, queries);

        // The codebook as a table of doubled coordinates, and its inverse for encoding.
        double[][] book = E8Bench.e8Book56881;
        byte[] tab = new byte[book.length * 8];
        HashMap<Long, Integer> index = new HashMap<>();
        for (int k = 0; k < book.length; k++) {
            long key = 0;
            for (int i = 0; i < 8; i++) {
                int t = (int) Math.round(2 * book[k][i]);
                tab[k * 8 + i] = (byte) t;
                key = key * 16 + (t + 8);
            }
            index.put(key, k);
        }

        // Tier 1.
        double[][] sample1 = Arrays.stream(sampleIdx).mapToObj(j -> u[j]).toArray(double[][]::new);
        E8Bench.E8Codec c1 = (E8Bench.E8Codec) E8Bench.tune(s -> new E8Bench.E8Codec("t1", s, 10, 56881, null), sample1);
        double[][] rec1 = new double[n][];
        char[] code1 = encode(c1, u, index, rec1);
        // Tier 2: the residual.
        double[][] res = new double[n][D];
        for (int j = 0; j < n; j++) for (int i = 0; i < D; i++) res[j][i] = u[j][i] - rec1[j][i];
        double[][] sample2 = Arrays.stream(sampleIdx).mapToObj(j -> res[j]).toArray(double[][]::new);
        E8Bench.E8Codec c2 = (E8Bench.E8Codec) E8Bench.tune(s -> new E8Bench.E8Codec("t2", s, 10, 56881, null), sample2);
        double[][] rec2 = new double[n][];
        char[] code2 = encode(c2, res, index, rec2);
        double s1 = c1.scale(), s2 = c2.scale();

        // Per-vector factors of the corrected estimator: score = |o|² − 2 g ⟨q, code⟩.
        double[] g1 = new double[n], g12 = new double[n];
        double err1 = 0, err12 = 0, signal = 0;
        for (int j = 0; j < n; j++) {
            double ro1 = 0, ro12 = 0;
            for (int i = 0; i < D; i++) {
                double r1 = rms[j] * rec1[j][i], r12 = rms[j] * (rec1[j][i] + rec2[j][i]);
                ro1 += r1 * base[j][i];
                ro12 += r12 * base[j][i];
                err1 += (base[j][i] - r1) * (base[j][i] - r1);
                err12 += (base[j][i] - r12) * (base[j][i] - r12);
            }
            signal += norm2[j];
            g1[j] = (ro1 > 0 ? norm2[j] / ro1 : 1) * rms[j] * s1 / 2;
            g12[j] = (ro12 > 0 ? norm2[j] / ro12 : 1) * rms[j] / 2;
        }

        float[] flat = new float[n * D];
        for (int j = 0; j < n; j++) for (int i = 0; i < D; i++) flat[j * D + i] = (float) base[j][i];
        float[][] qf = new float[nq][D];
        for (int q = 0; q < nq; q++) for (int i = 0; i < D; i++) qf[q][i] = (float) queries[q][i];

        System.out.printf("%n== %s: %d base, %d queries, dim %d (padded %d) ==%n", ds.name(), n, nq, raw, D);
        System.out.printf("tier 1 alone: %.2f dB; tiers 1+2: %.2f dB (single E8 code at 4 bits, from E8Bench: see results-glove.txt)%n",
                10 * Math.log10(signal / err1), 10 * Math.log10(signal / err12));

        // ---- two-tier recall
        int[] Rs = {10, 20, 50, 100, 200, 500, 1000};
        int Rmax = Rs[Rs.length - 1];
        long[] hitT2 = new long[Rs.length], hitExact = new long[Rs.length];
        long[] hitFull12 = new long[1];
        IntStream.range(0, nq).parallel().forEach(q -> {
            float[] qq = qf[q];
            int[] cand = topR(qq, code1, tab, g1, norm2, Rmax);
            Set<Integer> ex = new HashSet<>();
            for (int e : exact[q]) ex.add(e);
            for (int ri = 0; ri < Rs.length; ri++) {
                int R = Rs[ri];
                int[] byT2 = rerank(cand, R, j -> norm2[j] - 2 * g12[j] * (s1 * dotTab(qq, code1, j, tab) + s2 * dotTab(qq, code2, j, tab)));
                int[] byEx = rerank(cand, R, j -> norm2[j] - 2 * dotFlat(qq, flat, j));
                int h2 = 0, he = 0;
                for (int j : byT2) if (ex.contains(j)) h2++;
                for (int j : byEx) if (ex.contains(j)) he++;
                synchronized (hitT2) { hitT2[ri] += h2; hitExact[ri] += he; }
            }
            // Both tiers as one 4-bit scan, for reference.
            int[] all = new int[n];
            for (int j = 0; j < n; j++) all[j] = j;
            int[] full = rerank(all, n, j -> norm2[j] - 2 * g12[j] * (s1 * dotTab(qq, code1, j, tab) + s2 * dotTab(qq, code2, j, tab)));
            int h = 0;
            for (int j : full) if (ex.contains(j)) h++;
            synchronized (hitFull12) { hitFull12[0] += h; }
        });
        System.out.printf("both tiers as one full scan (4 bits/dim): recall@10 %.3f%n", hitFull12[0] / (10.0 * nq));
        System.out.printf("%-26s", "scan tier 1, keep R:");
        for (int R : Rs) System.out.printf("%7d", R);
        System.out.printf("%n%-26s", "  rerank with tier 2");
        for (int ri = 0; ri < Rs.length; ri++) System.out.printf("%7.3f", hitT2[ri] / (10.0 * nq));
        System.out.printf("%n%-26s", "  rerank with float vectors");
        for (int ri = 0; ri < Rs.length; ri++) System.out.printf("%7.3f", hitExact[ri] / (10.0 * nq));
        System.out.println();

        // ---- 1-bit codes from the 241-point codebook, and a 2-bit code made of two of them (base + residual).
        // Both are scored with one per-query lookup table of ⟨q_block, codeword⟩, 241 entries per block.
        double[][] b241 = E8Bench.e8Book241;
        HashMap<Long, Integer> idx241 = new HashMap<>();
        for (int k = 0; k < b241.length; k++) {
            long key = 0;
            for (int i = 0; i < 8; i++) key = key * 16 + ((int) Math.round(2 * b241[k][i]) + 8);
            idx241.put(key, k);
        }
        E8Bench.E8Codec a1 = (E8Bench.E8Codec) E8Bench.tune(s -> new E8Bench.E8Codec("a1", s, 2, 241, b241), sample1);
        double[][] recA = new double[n][];
        char[] codeA = encode(a1, u, idx241, recA);
        double[][] resA = new double[n][D];
        for (int j = 0; j < n; j++) for (int i = 0; i < D; i++) resA[j][i] = u[j][i] - recA[j][i];
        double[][] sampleA = Arrays.stream(sampleIdx).mapToObj(j -> resA[j]).toArray(double[][]::new);
        E8Bench.E8Codec a2 = (E8Bench.E8Codec) E8Bench.tune(s -> new E8Bench.E8Codec("a2", s, 2, 241, b241), sampleA);
        double[][] recB = new double[n][];
        char[] codeB = encode(a2, resA, idx241, recB);
        double sA = a1.scale(), sB = a2.scale();
        double[] gA = new double[n], gAB = new double[n];
        double errA = 0, errAB = 0;
        for (int j = 0; j < n; j++) {
            double roA = 0, roAB = 0;
            for (int i = 0; i < D; i++) {
                double rA = rms[j] * recA[j][i], rAB = rms[j] * (recA[j][i] + recB[j][i]);
                roA += rA * base[j][i];
                roAB += rAB * base[j][i];
                errA += (base[j][i] - rA) * (base[j][i] - rA);
                errAB += (base[j][i] - rAB) * (base[j][i] - rAB);
            }
            gA[j] = (roA > 0 ? norm2[j] / roA : 1) * rms[j];
            gAB[j] = (roAB > 0 ? norm2[j] / roAB : 1) * rms[j];
        }
        System.out.printf("%nE8-241 alone (1 bit/dim): %.2f dB; E8-241 + residual E8-241 (1.98 bits/dim): %.2f dB%n",
                10 * Math.log10(signal / errA), 10 * Math.log10(signal / errAB));
        long[] hA = new long[Rs.length], hAB = new long[Rs.length];
        long[] fullA = new long[1], fullAB = new long[1];
        IntStream.range(0, nq).parallel().forEach(q -> {
            float[] lut = lut241(qf[q]);
            Set<Integer> ex = new HashSet<>();
            for (int e : exact[q]) ex.add(e);
            int[] candA = topRBy(j -> norm2[j] - 2 * gA[j] * sA * lutSum(lut, codeA, j), Rmax);
            int[] candAB = topRBy(j -> norm2[j] - 2 * gAB[j] * (sA * lutSum(lut, codeA, j) + sB * lutSum(lut, codeB, j)), Rmax);
            int fa = 0, fab = 0;
            for (int i = 0; i < 10; i++) { if (ex.contains(candA[i])) fa++; if (ex.contains(candAB[i])) fab++; }
            long[] a = new long[Rs.length], ab = new long[Rs.length];
            for (int ri = 0; ri < Rs.length; ri++) {
                int R = Rs[ri];
                for (int j : rerank(candA, R, j -> norm2[j] - 2 * dotFlat(qf[q], flat, j))) if (ex.contains(j)) a[ri]++;
                for (int j : rerank(candAB, R, j -> norm2[j] - 2 * dotFlat(qf[q], flat, j))) if (ex.contains(j)) ab[ri]++;
            }
            synchronized (hA) {
                fullA[0] += fa;
                fullAB[0] += fab;
                for (int ri = 0; ri < Rs.length; ri++) { hA[ri] += a[ri]; hAB[ri] += ab[ri]; }
            }
        });
        System.out.printf("full-scan recall@10: E8-241 %.3f, E8-241 + residual %.3f%n", fullA[0] / (10.0 * nq), fullAB[0] / (10.0 * nq));
        System.out.printf("%-26s", "scan, keep R:");
        for (int R : Rs) System.out.printf("%7d", R);
        System.out.printf("%n%-26s", "  E8-241, float rerank");
        for (int ri = 0; ri < Rs.length; ri++) System.out.printf("%7.3f", hA[ri] / (10.0 * nq));
        System.out.printf("%n%-26s", "  E8-241x2, float rerank");
        for (int ri = 0; ri < Rs.length; ri++) System.out.printf("%7.3f", hAB[ri] / (10.0 * nq));
        System.out.println();

        // ---- scoring throughput, single thread
        SplittableRandom r = new SplittableRandom(17);
        byte[] int8 = new byte[n * D];
        for (int j = 0; j < n; j++) for (int i = 0; i < D; i++) int8[j * D + i] = (byte) Math.max(-127, Math.min(127, Math.round(u[j][i] * 32)));
        byte[] pq8 = new byte[n * B], e241 = new byte[n * B], pq4 = new byte[n * 2 * B];
        for (int i = 0; i < pq8.length; i++) pq8[i] = (byte) r.nextInt(256);
        for (int i = 0; i < e241.length; i++) e241[i] = (byte) r.nextInt(241);
        for (int i = 0; i < pq4.length; i++) pq4[i] = (byte) r.nextInt(256);
        float[] lut256 = new float[B * 256], lut241 = new float[B * 241], lut4 = new float[2 * B * 256];
        int TQ = 20;

        System.out.printf("%-34s %8s %10s%n", "scoring, one thread", "ns/vec", "Mvec/s");
        time("float32 dot", TQ, q -> { double s = 0; for (int j = 0; j < n; j++) s += dotFlat(qf[q], flat, j); return s; });
        time("int8 scalar codes (8 bits/dim)", TQ, q -> {
            double s = 0; float[] qq = qf[q];
            for (int j = 0; j < n; j++) { float a = 0; int o = j * D; for (int i = 0; i < D; i++) a += qq[i] * int8[o + i]; s += a; }
            return s;
        });
        time("PQ8 lookup table (1 bit/dim)", TQ, q -> {
            for (int i = 0; i < lut256.length; i++) lut256[i] = qf[q][i % D];
            double s = 0;
            for (int j = 0; j < n; j++) { float a = 0; int o = j * B; for (int b = 0; b < B; b++) a += lut256[b * 256 + (pq8[o + b] & 0xff)]; s += a; }
            return s;
        });
        time("E8-241 lookup table (1 bit/dim)", TQ, q -> {
            float[] qq = qf[q];
            for (int b = 0; b < B; b++) for (int k = 0; k < 241; k++) {
                float a = 0; for (int i = 0; i < 8; i++) a += qq[b * 8 + i] * (float) E8Bench.e8Book241[k][i];
                lut241[b * 241 + k] = a;
            }
            double s = 0;
            for (int j = 0; j < n; j++) { float a = 0; int o = j * B; for (int b = 0; b < B; b++) a += lut241[b * 241 + (e241[o + b] & 0xff)]; s += a; }
            return s;
        });
        time("PQ4 lookup table (2 bits/dim)", TQ, q -> {
            for (int i = 0; i < lut4.length; i++) lut4[i] = qf[q][i % D];
            double s = 0; int B2 = 2 * B;
            for (int j = 0; j < n; j++) { float a = 0; int o = j * B2; for (int b = 0; b < B2; b++) a += lut4[b * 256 + (pq4[o + b] & 0xff)]; s += a; }
            return s;
        });
        time("E8-56881 table decode (2 bits/dim)", TQ, q -> {
            double s = 0;
            for (int j = 0; j < n; j++) s += dotTab(qf[q], code1, j, tab);
            return s;
        });
        time("E8-241 + residual, two lookups (2)", TQ, q -> {
            float[] lut = lut241(qf[q]);
            float fa = (float) sA, fb = (float) sB;
            double s = 0;
            for (int j = 0; j < n; j++) {
                float x = 0, y = 0;
                int o = j * B;
                for (int b = 0; b < B; b++) { x += lut[b * 241 + codeA[o + b]]; y += lut[b * 241 + codeB[o + b]]; }
                s += fa * x + fb * y;
            }
            return s;
        });
        time("two tiers, R = 100 (whole query)", TQ, q -> {
            float[] qq = qf[q];
            int[] cand = topR(qq, code1, tab, g1, norm2, 100);
            int[] top = rerank(cand, 100, j -> norm2[j] - 2 * g12[j] * (s1 * dotTab(qq, code1, j, tab) + s2 * dotTab(qq, code2, j, tab)));
            return top[0];
        });
    }

    static char[] encode(E8Bench.E8Codec c, double[][] in, HashMap<Long, Integer> index, double[][] rec) {
        char[] codes = new char[in.length * B];
        double s = c.scale();
        IntStream.range(0, in.length).parallel().forEach(j -> {
            double[] o = new double[D];
            c.code(in[j], o);
            rec[j] = o;
            for (int b = 0; b < B; b++) {
                long key = 0;
                for (int i = 0; i < 8; i++) key = key * 16 + ((int) Math.round(2 * o[b * 8 + i] / s) + 8);
                codes[j * B + b] = (char) (int) index.get(key);
            }
        });
        return codes;
    }

    static float dotTab(float[] q, char[] codes, int j, byte[] tab) {
        float s = 0;
        int o = j * B;
        for (int b = 0; b < B; b++) {
            int t = codes[o + b] * 8, qo = b * 8;
            s += q[qo] * tab[t] + q[qo + 1] * tab[t + 1] + q[qo + 2] * tab[t + 2] + q[qo + 3] * tab[t + 3]
                    + q[qo + 4] * tab[t + 4] + q[qo + 5] * tab[t + 5] + q[qo + 6] * tab[t + 6] + q[qo + 7] * tab[t + 7];
        }
        return s;
    }

    static float dotFlat(float[] q, float[] flat, int j) {
        float s = 0;
        int o = j * D;
        for (int i = 0; i < D; i++) s += q[i] * flat[o + i];
        return s;
    }

    static float[] lut241(float[] q) {
        float[] lut = new float[B * 241];
        for (int b = 0; b < B; b++)
            for (int k = 0; k < 241; k++) {
                float a = 0;
                for (int i = 0; i < 8; i++) a += q[b * 8 + i] * (float) E8Bench.e8Book241[k][i];
                lut[b * 241 + k] = a;
            }
        return lut;
    }

    static float lutSum(float[] lut, char[] codes, int j) {
        float s = 0;
        int o = j * B;
        for (int b = 0; b < B; b++) s += lut[b * 241 + codes[o + b]];
        return s;
    }

    /** The R best vectors under any score, best first. */
    static int[] topRBy(java.util.function.IntToDoubleFunction score, int R) {
        double[] hs = new double[R];
        int[] hi = new int[R];
        int size = 0;
        for (int j = 0; j < n; j++) {
            double sc = score.applyAsDouble(j);
            if (size < R) { hs[size] = sc; hi[size] = j; siftUp(hs, hi, size++); }
            else if (sc < hs[0]) { hs[0] = sc; hi[0] = j; siftDown(hs, hi, size); }
        }
        Integer[] ord = new Integer[size];
        for (int i = 0; i < size; i++) ord[i] = i;
        Arrays.sort(ord, Comparator.comparingDouble(i -> hs[i]));
        int[] out = new int[size];
        for (int i = 0; i < size; i++) out[i] = hi[ord[i]];
        return out;
    }

    /** The R best vectors by tier-1 corrected score, best first. */
    static int[] topR(float[] q, char[] code1, byte[] tab, double[] g1, double[] norm2, int R) {
        double[] hs = new double[R];
        int[] hi = new int[R];
        int size = 0;
        for (int j = 0; j < n; j++) {
            double sc = norm2[j] - 2 * g1[j] * dotTab(q, code1, j, tab);
            if (size < R) { hs[size] = sc; hi[size] = j; siftUp(hs, hi, size++); }
            else if (sc < hs[0]) { hs[0] = sc; hi[0] = j; siftDown(hs, hi, size); }
        }
        Integer[] ord = new Integer[size];
        for (int i = 0; i < size; i++) ord[i] = i;
        Arrays.sort(ord, Comparator.comparingDouble(i -> hs[i]));
        int[] out = new int[size];
        for (int i = 0; i < size; i++) out[i] = hi[ord[i]];
        return out;
    }

    static void siftUp(double[] h, int[] id, int i) {
        while (i > 0) { int p = (i - 1) / 2; if (h[p] >= h[i]) break; swap(h, id, p, i); i = p; }
    }

    static void siftDown(double[] h, int[] id, int size) {
        int i = 0;
        while (true) {
            int l = 2 * i + 1, r = l + 1, m = i;
            if (l < size && h[l] > h[m]) m = l;
            if (r < size && h[r] > h[m]) m = r;
            if (m == i) return;
            swap(h, id, i, m);
            i = m;
        }
    }

    static void swap(double[] h, int[] id, int a, int b) {
        double t = h[a]; h[a] = h[b]; h[b] = t;
        int u = id[a]; id[a] = id[b]; id[b] = u;
    }

    /** The 10 best of the first R candidates under the given score. */
    static int[] rerank(int[] cand, int R, java.util.function.IntToDoubleFunction score) {
        int k = Math.min(10, R);
        double[] best = new double[k];
        int[] idx = new int[k];
        Arrays.fill(best, Double.MAX_VALUE);
        for (int c = 0; c < R; c++) {
            int j = cand[c];
            double d = score.applyAsDouble(j);
            if (d < best[k - 1]) {
                int p = k - 1;
                while (p > 0 && best[p - 1] > d) { best[p] = best[p - 1]; idx[p] = idx[p - 1]; p--; }
                best[p] = d;
                idx[p] = j;
            }
        }
        return idx;
    }

    static void time(String name, int queries, java.util.function.IntToDoubleFunction body) {
        for (int q = 0; q < 3; q++) sink += body.applyAsDouble(q); // warm up
        long t0 = System.nanoTime();
        for (int q = 0; q < queries; q++) sink += body.applyAsDouble(q);
        double ns = (System.nanoTime() - t0) / (double) queries / n;
        System.out.printf("%-34s %8.2f %10.1f%n", name, ns, 1e3 / ns);
    }
}
