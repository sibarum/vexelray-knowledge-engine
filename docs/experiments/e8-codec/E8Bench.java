import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleFunction;
import java.util.stream.IntStream;

/**
 * E8 vector codec against scalar quantization and product quantization, at matched bits per dimension.
 *
 * Every codec sees the same input: vectors centred on the dataset mean, rotated by a fixed randomized Hadamard
 * transform, and divided by their own RMS (one float per vector, the same overhead for every codec, not counted in
 * bits/dim). After that each coordinate is roughly N(0,1).
 *
 *   SQb      uniform scalar quantizer, b bits per coordinate, step tuned.
 *   PQm      product quantizer, m-dim subvectors, 256 k-means centroids each (8 bits per m dims), trained on the data.
 *   E8-N     each 8-dim block snapped to the E8 lattice, scale tuned, codebook = the N lattice points of norm^2 <= L.
 *
 * E8 and SQ are data-independent: no training, so the codebook never goes stale and every replica encodes alike.
 *
 * Usage: java -Xmx8g E8Bench.java [file.fvecs ...]   (no arguments: synthetic datasets only)
 */
public class E8Bench {
    static final int K = 10;
    static int D;

    // ------------------------------------------------------------------ E8

    /** Nearest point of D8 + shift·1 (D8 = integer vectors with even sum) to y, written to p. */
    static void nearestD8(double[] y, double shift, double[] p) {
        long sum = 0;
        int worst = 0;
        double worstErr = -1;
        for (int i = 0; i < 8; i++) {
            double v = y[i] - shift, r = Math.rint(v);
            p[i] = r;
            sum += (long) r;
            double e = Math.abs(v - r);
            if (e > worstErr) { worstErr = e; worst = i; }
        }
        if ((sum & 1) != 0) p[worst] += (y[worst] - shift) >= p[worst] ? 1 : -1;
        for (int i = 0; i < 8; i++) p[i] += shift;
    }

    static double dist2(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < 8; i++) { double d = a[i] - b[i]; s += d * d; }
        return s;
    }

    static double norm2(double[] a) {
        double s = 0;
        for (int i = 0; i < 8; i++) s += a[i] * a[i];
        return s;
    }

    /** Conway–Sloane: E8 = D8 ∪ (D8 + ½). */
    static void nearestE8(double[] y, double[] p, double[] tmp) {
        nearestD8(y, 0, p);
        nearestD8(y, 0.5, tmp);
        if (dist2(y, tmp) < dist2(y, p)) System.arraycopy(tmp, 0, p, 0, 8);
    }

    /** All E8 points with norm^2 <= limit, by enumeration in doubled coordinates. */
    static List<double[]> enumerateE8(int limit) {
        List<double[]> out = new ArrayList<>();
        int max = (int) Math.floor(Math.sqrt(4.0 * limit));
        for (int parity = 0; parity <= 1; parity++) enumRec(new int[8], 0, 0, 4 * limit, max, parity, out);
        return out;
    }

    static void enumRec(int[] t, int i, int n2, int lim, int max, int parity, List<double[]> out) {
        if (i == 8) {
            int s = 0;
            for (int v : t) s += v;
            if (Math.floorMod(s, 4) == 0) {
                double[] p = new double[8];
                for (int k = 0; k < 8; k++) p[k] = t[k] / 2.0;
                out.add(p);
            }
            return;
        }
        for (int v = -max; v <= max; v++) {
            if (Math.floorMod(v, 2) != parity || n2 + v * v > lim) continue;
            t[i] = v;
            enumRec(t, i + 1, n2 + v * v, lim, max, parity, out);
        }
    }

    /** Number of E8 points with norm^2 <= 2M: 1 + 240 Σ σ3(m). */
    static long thetaCount(int M) {
        long c = 1;
        for (int m = 1; m <= M; m++) {
            long s3 = 0;
            for (int k = 1; k <= m; k++) if (m % k == 0) s3 += (long) k * k * k;
            c += 240 * s3;
        }
        return c;
    }

    static final LongAdder overloads = new LongAdder(), blocks = new LongAdder();

    interface Codec {
        String name();
        double bitsPerDim();
        void code(double[] u, double[] out); // u: D normalized coordinates; out: reconstruction
    }

    record E8Codec(String name, double scale, int limit, long size, double[][] book) implements Codec {
        public double bitsPerDim() { return Math.log(size) / Math.log(2) / 8; }

        public void code(double[] u, double[] out) {
            double[] y = new double[8], p = new double[8], tmp = new double[8], z = new double[8];
            for (int b = 0; b < D; b += 8) {
                for (int i = 0; i < 8; i++) y[i] = u[b + i] / scale;
                blocks.increment();
                if (book != null) {
                    double best = Double.MAX_VALUE;
                    for (double[] c : book) {
                        double d = dist2(y, c);
                        if (d < best) { best = d; System.arraycopy(c, 0, p, 0, 8); }
                    }
                } else {
                    nearestE8(y, p, tmp);
                    if (norm2(p) > limit + 1e-9) {
                        // Overload: shrink the input until it decodes inside the codebook.
                        overloads.increment();
                        double lo = 0, hi = 1;
                        Arrays.fill(p, 0);
                        double[] q = new double[8];
                        for (int it = 0; it < 30; it++) {
                            double mid = (lo + hi) / 2;
                            for (int i = 0; i < 8; i++) z[i] = y[i] * mid;
                            nearestE8(z, q, tmp);
                            if (norm2(q) <= limit + 1e-9) { lo = mid; System.arraycopy(q, 0, p, 0, 8); }
                            else hi = mid;
                        }
                    }
                }
                for (int i = 0; i < 8; i++) out[b + i] = p[i] * scale;
            }
        }
    }

    record SQ(String name, int bits, double step) implements Codec {
        public double bitsPerDim() { return bits; }

        public void code(double[] u, double[] out) {
            int lo = -(1 << (bits - 1)), hi = (1 << (bits - 1)) - 1;
            for (int i = 0; i < D; i++) {
                long k = (long) Math.floor(u[i] / step);
                out[i] = (Math.max(lo, Math.min(hi, k)) + 0.5) * step;
            }
        }
    }

    /**
     * Extended-RaBitQ style: a b-bit midrise grid whose step is chosen per vector (64 candidates) to maximize the
     * cosine between the code and the vector, then rescaled. Meant to be read with the corrected estimator, where only
     * the code's direction matters; its plain reconstruction uses one more float per vector than the others.
     */
    record RQ(String name, int bits) implements Codec {
        public double bitsPerDim() { return bits; }

        public void code(double[] u, double[] out) {
            int half = 1 << (bits - 1);
            double max = 0;
            for (double v : u) max = Math.max(max, Math.abs(v));
            double bestCos = -2;
            double[] y = new double[D];
            for (int s = 0; s < 64; s++) {
                double step = max / half * (0.3 + 0.7 * s / 63.0);
                double dot = 0, n2 = 0;
                for (int i = 0; i < D; i++) {
                    long k = Math.max(-half, Math.min(half - 1, (long) Math.floor(u[i] / step)));
                    y[i] = k + 0.5;
                    dot += y[i] * u[i];
                    n2 += y[i] * y[i];
                }
                double cos = dot / Math.sqrt(n2);
                if (cos > bestCos) { bestCos = cos; System.arraycopy(y, 0, out, 0, D); }
            }
            double dot = 0, n2 = 0;
            for (int i = 0; i < D; i++) { dot += out[i] * u[i]; n2 += out[i] * out[i]; }
            for (int i = 0; i < D; i++) out[i] *= dot / n2;
        }
    }

    record PQ(String name, int m, double[][][] cent) implements Codec {
        public double bitsPerDim() { return 8.0 / m; }

        public void code(double[] u, double[] out) {
            for (int s = 0; s < D / m; s++) {
                double best = Double.MAX_VALUE;
                int bi = 0;
                for (int c = 0; c < cent[s].length; c++) {
                    double d = 0;
                    for (int i = 0; i < m; i++) { double e = u[s * m + i] - cent[s][c][i]; d += e * e; }
                    if (d < best) { best = d; bi = c; }
                }
                System.arraycopy(cent[s][bi], 0, out, s * m, m);
            }
        }
    }

    static PQ trainPQ(int m, double[][] sample, long seed) {
        int S = D / m, Kc = 256;
        double[][][] cent = new double[S][][];
        IntStream.range(0, S).parallel().forEach(s -> {
            SplittableRandom r = new SplittableRandom(seed + s);
            int n = sample.length;
            double[][] x = new double[n][m];
            for (int j = 0; j < n; j++) System.arraycopy(sample[j], s * m, x[j], 0, m);
            // k-means++ init
            double[][] c = new double[Kc][];
            c[0] = x[r.nextInt(n)].clone();
            double[] dmin = new double[n];
            Arrays.fill(dmin, Double.MAX_VALUE);
            for (int k = 1; k < Kc; k++) {
                double tot = 0;
                for (int j = 0; j < n; j++) { dmin[j] = Math.min(dmin[j], d2(x[j], c[k - 1])); tot += dmin[j]; }
                double t = r.nextDouble() * tot;
                int pick = 0;
                for (; pick < n - 1; pick++) { t -= dmin[pick]; if (t <= 0) break; }
                c[k] = x[pick].clone();
            }
            int[] a = new int[n];
            for (int it = 0; it < 25; it++) {
                double[][] sum = new double[Kc][m];
                int[] cnt = new int[Kc];
                for (int j = 0; j < n; j++) {
                    double best = Double.MAX_VALUE;
                    for (int k = 0; k < Kc; k++) { double d = d2(x[j], c[k]); if (d < best) { best = d; a[j] = k; } }
                    cnt[a[j]]++;
                    for (int i = 0; i < m; i++) sum[a[j]][i] += x[j][i];
                }
                for (int k = 0; k < Kc; k++) if (cnt[k] > 0) for (int i = 0; i < m; i++) c[k][i] = sum[k][i] / cnt[k];
            }
            cent[s] = c;
        });
        return new PQ("PQ" + m, m, cent);
    }

    static double d2(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) { double d = a[i] - b[i]; s += d * d; }
        return s;
    }

    /** Tunes the scale parameter of a codec family to minimize reconstruction MSE on a sample. */
    static Codec tune(DoubleFunction<Codec> f, double[][] sample) {
        double bestC = 1, bestE = Double.MAX_VALUE;
        double lo = Math.log(0.01), hi = Math.log(10);
        for (int round = 0; round < 3; round++) {
            int steps = 24;
            double step = (hi - lo) / steps;
            for (int i = 0; i <= steps; i++) {
                double c = Math.exp(lo + i * step);
                double e = mse(f.apply(c), sample);
                if (e < bestE) { bestE = e; bestC = c; }
            }
            lo = Math.log(bestC) - 2 * step;
            hi = Math.log(bestC) + 2 * step;
        }
        return f.apply(bestC);
    }

    static double mse(Codec c, double[][] sample) {
        return Arrays.stream(sample).parallel().mapToDouble(u -> {
            double[] o = new double[D];
            c.code(u, o);
            return d2(u, o);
        }).sum() / ((double) sample.length * D);
    }

    // ------------------------------------------------------------------ data

    record Dataset(String name, float[][] base, float[][] queries) {}

    static Dataset gaussian(int n, int q, int dim, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        float[][] b = new float[n][dim], qs = new float[q][dim];
        for (float[] v : b) for (int i = 0; i < dim; i++) v[i] = (float) gauss(r);
        for (float[] v : qs) for (int i = 0; i < dim; i++) v[i] = (float) gauss(r);
        return new Dataset("gauss-" + dim, b, qs);
    }

    /** Gaussian mixture with a decaying spectrum: a crude stand-in for embeddings. */
    static Dataset clusters(int n, int q, int dim, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        double[] sd = new double[dim];
        for (int i = 0; i < dim; i++) sd[i] = Math.pow(1 + i, -0.4);
        int C = 2000;
        double[][] ctr = new double[C][dim];
        for (double[] c : ctr) for (int i = 0; i < dim; i++) c[i] = gauss(r) * sd[i];
        float[][] b = new float[n][dim], qs = new float[q][dim];
        for (float[][] set : new float[][][] {b, qs})
            for (float[] v : set) {
                double[] c = ctr[r.nextInt(C)];
                for (int i = 0; i < dim; i++) v[i] = (float) (c[i] + 0.5 * gauss(r) * sd[i]);
            }
        return new Dataset("clusters-" + dim, b, qs);
    }

    static double gauss(SplittableRandom r) {
        double u = r.nextDouble(), v = r.nextDouble();
        return Math.sqrt(-2 * Math.log(1 - u)) * Math.cos(2 * Math.PI * v);
    }

    static float[][] readFvecs(String path, int max) throws Exception {
        try (var in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(path), 1 << 20))) {
            List<float[]> out = new ArrayList<>();
            byte[] four = new byte[4];
            while (out.size() < max) {
                try { in.readFully(four); } catch (java.io.EOFException e) { break; }
                int d = java.nio.ByteBuffer.wrap(four).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
                byte[] buf = new byte[4 * d];
                in.readFully(buf);
                var fb = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                float[] v = new float[d];
                fb.get(v);
                out.add(v);
            }
            return out.toArray(new float[0][]);
        }
    }

    /** GloVe vectors of one dimension, read straight from glove.6B.zip, normalized to unit length (angular). */
    static float[][] readGlove(String zip, int dim) throws Exception {
        try (var zf = new java.util.zip.ZipFile(zip)) {
            var e = zf.getEntry("glove.6B." + dim + "d.txt");
            List<float[]> out = new ArrayList<>();
            try (var br = new java.io.BufferedReader(new java.io.InputStreamReader(zf.getInputStream(e),
                    java.nio.charset.StandardCharsets.UTF_8), 1 << 20)) {
                for (String line; (line = br.readLine()) != null; ) {
                    String[] t = line.split(" ");
                    float[] v = new float[dim];
                    double n2 = 0;
                    for (int i = 0; i < dim; i++) { v[i] = Float.parseFloat(t[t.length - dim + i]); n2 += v[i] * v[i]; }
                    if (n2 == 0) continue;
                    float f = (float) (1 / Math.sqrt(n2));
                    for (int i = 0; i < dim; i++) v[i] *= f;
                    out.add(v);
                }
            }
            return out.toArray(new float[0][]);
        }
    }

    static Dataset glove(String zip, int dim, int queries) throws Exception {
        float[][] all = readGlove(zip, dim);
        Integer[] idx = new Integer[all.length];
        for (int i = 0; i < idx.length; i++) idx[i] = i;
        SplittableRandom r = new SplittableRandom(3);
        for (int i = idx.length - 1; i > 0; i--) { int j = r.nextInt(i + 1); Integer t = idx[i]; idx[i] = idx[j]; idx[j] = t; }
        float[][] q = new float[queries][], b = new float[all.length - queries][];
        for (int i = 0; i < all.length; i++) (i < queries ? q : b)[i < queries ? i : i - queries] = all[idx[i]];
        return new Dataset("glove-" + dim, b, q);
    }

    // ------------------------------------------------------------------ transform

    /**
     * Centre, pad, rotate. A power-of-two dimension gets three rounds of random signs + Walsh–Hadamard; any other
     * (a multiple of 8) gets a dense random orthogonal matrix.
     */
    static double[][] prepare(float[][] x, double[] mean, int dim, long seed) {
        SplittableRandom r = new SplittableRandom(seed);
        boolean pow2 = Integer.bitCount(dim) == 1;
        double[][] signs = new double[3][dim];
        for (double[] s : signs) for (int i = 0; i < dim; i++) s[i] = r.nextBoolean() ? 1 : -1;
        double[][] rot = pow2 ? null : orthogonal(dim, r);
        double[][] out = new double[x.length][];
        IntStream.range(0, x.length).parallel().forEach(j -> {
            double[] v = new double[dim];
            for (int i = 0; i < x[j].length; i++) v[i] = x[j][i] - mean[i];
            if (pow2) {
                for (double[] s : signs) {
                    for (int i = 0; i < dim; i++) v[i] *= s[i];
                    fwht(v);
                    double f = 1 / Math.sqrt(dim);
                    for (int i = 0; i < dim; i++) v[i] *= f;
                }
            } else {
                double[] w = new double[dim];
                for (int i = 0; i < dim; i++) { double s = 0; for (int k = 0; k < dim; k++) s += rot[i][k] * v[k]; w[i] = s; }
                v = w;
            }
            out[j] = v;
        });
        return out;
    }

    /** Random orthogonal matrix: Gaussian rows, Gram–Schmidt applied twice. */
    static double[][] orthogonal(int n, SplittableRandom r) {
        double[][] m = new double[n][n];
        for (double[] row : m) for (int i = 0; i < n; i++) row[i] = gauss(r);
        for (int pass = 0; pass < 2; pass++)
            for (int i = 0; i < n; i++) {
                for (int k = 0; k < i; k++) {
                    double d = 0;
                    for (int t = 0; t < n; t++) d += m[i][t] * m[k][t];
                    for (int t = 0; t < n; t++) m[i][t] -= d * m[k][t];
                }
                double nn = 0;
                for (int t = 0; t < n; t++) nn += m[i][t] * m[i][t];
                nn = Math.sqrt(nn);
                for (int t = 0; t < n; t++) m[i][t] /= nn;
            }
        return m;
    }

    static void fwht(double[] a) {
        for (int h = 1; h < a.length; h <<= 1)
            for (int i = 0; i < a.length; i += h << 1)
                for (int j = i; j < i + h; j++) { double x = a[j], y = a[j + h]; a[j] = x + y; a[j + h] = x - y; }
    }

    /** The K base vectors with the least score c[j] − 2⟨q, w[j]⟩ (= squared distance minus |q|² when c = |w|²). */
    static int[][] topK(double[][] w, double[] c, double[][] queries) {
        int[][] res = new int[queries.length][];
        IntStream.range(0, queries.length).parallel().forEach(qi -> {
            double[] q = queries[qi];
            int[] idx = new int[K];
            double[] dist = new double[K];
            Arrays.fill(dist, Double.MAX_VALUE);
            for (int j = 0; j < w.length; j++) {
                double[] b = w[j];
                double dot = 0;
                for (int i = 0; i < q.length; i++) dot += q[i] * b[i];
                double d = c[j] - 2 * dot;
                if (d < dist[K - 1]) {
                    int p = K - 1;
                    while (p > 0 && dist[p - 1] > d) { dist[p] = dist[p - 1]; idx[p] = idx[p - 1]; p--; }
                    dist[p] = d;
                    idx[p] = j;
                }
            }
            res[qi] = idx;
        });
        return res;
    }

    static double recall(int[][] exact, int[][] got) {
        long hit = 0;
        for (int q = 0; q < exact.length; q++) {
            Set<Integer> s = new HashSet<>();
            for (int i : exact[q]) s.add(i);
            for (int i : got[q]) if (s.contains(i)) hit++;
        }
        return (double) hit / (exact.length * (long) K);
    }

    // ------------------------------------------------------------------ main

    static double[][] e8Book241, e8Book56881;

    public static void main(String[] args) throws Exception {
        checkLattice();
        List<Dataset> sets = new ArrayList<>();
        if (args.length == 0) {
            sets.add(gaussian(100_000, 500, 128, 1));
            sets.add(clusters(100_000, 500, 128, 2));
        } else if (args[0].equals("glove")) {
            for (int i = 2; i < args.length; i++) run(glove(args[1], Integer.parseInt(args[i]), 1000));
            return;
        } else {
            for (int i = 0; i + 1 < args.length; i += 2)
                sets.add(new Dataset(args[i], readFvecs(args[i], 200_000), readFvecs(args[i + 1], 500)));
        }
        for (Dataset ds : sets) run(ds);
    }

    static void checkLattice() {
        List<double[]> b2 = enumerateE8(2), b10 = enumerateE8(10);
        System.out.printf("E8 points with norm^2 <= 2: enumerated %d, theta series %d%n", b2.size(), thetaCount(1));
        System.out.printf("E8 points with norm^2 <= 10: enumerated %d, theta series %d%n", b10.size(), thetaCount(5));
        e8Book241 = b2.toArray(new double[0][]);
        e8Book56881 = b10.toArray(new double[0][]);
        // Decoder check: nearestE8 agrees with brute force over the norm^2<=10 points for inputs well inside.
        SplittableRandom r = new SplittableRandom(7);
        double[] y = new double[8], p = new double[8], t = new double[8];
        int bad = 0;
        for (int k = 0; k < 200_000; k++) {
            for (int i = 0; i < 8; i++) y[i] = gauss(r) * 0.5;
            nearestE8(y, p, t);
            double best = Double.MAX_VALUE;
            for (double[] c : e8Book56881) best = Math.min(best, dist2(y, c));
            if (dist2(y, p) > best + 1e-12) bad++;
        }
        System.out.printf("decoder vs brute force on 200000 random points: %d disagreements%n", bad);
    }

    static void run(Dataset ds) {
        int raw = ds.base()[0].length;
        D = (raw + 7) / 8 * 8;
        double[] mean = new double[raw];
        for (float[] v : ds.base()) for (int i = 0; i < raw; i++) mean[i] += v[i];
        for (int i = 0; i < raw; i++) mean[i] /= ds.base().length;
        double[][] base = prepare(ds.base(), mean, D, 99), queries = prepare(ds.queries(), mean, D, 99);
        int n = base.length;
        double[] rms = new double[n];
        double[][] u = new double[n][D];
        for (int j = 0; j < n; j++) {
            rms[j] = Math.sqrt(d2(base[j], new double[D]) / D);
            for (int i = 0; i < D; i++) u[j][i] = base[j][i] / rms[j];
        }
        double[][] sample = new double[2000][];
        SplittableRandom r = new SplittableRandom(5);
        for (int i = 0; i < sample.length; i++) sample[i] = u[r.nextInt(n)];
        double[][] train = new double[20_000][];
        for (int i = 0; i < train.length; i++) train[i] = u[r.nextInt(n)];

        double[] norm2 = new double[n];
        for (int j = 0; j < n; j++) norm2[j] = d2(base[j], new double[D]);
        int[][] exact = topK(base, norm2, queries);
        double signal = Arrays.stream(norm2).sum();

        System.out.printf("%n== %s: %d base, %d queries, dim %d (padded %d) ==%n", ds.name(), n, queries.length, raw, D);
        System.out.printf("%-10s %8s %6s %8s %8s %9s %9s %8s %7s %8s %5s%n", "codec", "bits/dim", "B/vec", "SNR dB",
                "bound dB", "recall@10", "recall*", "overload", "us/vec", "hash", "seq=");

        List<Codec> codecs = new ArrayList<>();
        codecs.add(tune(c -> new SQ("SQ1", 1, c), sample));
        codecs.add(tune(c -> new E8Codec("E8-241", c, 2, 241, e8Book241), sample));
        codecs.add(trainPQ(8, train, 11));
        codecs.add(tune(c -> new SQ("SQ2", 2, c), sample));
        codecs.add(tune(c -> new E8Codec("E8-56881", c, 10, 56881, null), sample));
        codecs.add(trainPQ(4, train, 12));
        int M = 1;
        while (thetaCount(M + 1) <= (1L << 32)) M++;
        long size4 = thetaCount(M);
        int lim4 = 2 * M;
        codecs.add(tune(c -> new SQ("SQ4", 4, c), sample));
        codecs.add(tune(c -> new E8Codec("E8-" + String.format("%.2g", (double) size4), c, lim4, size4, null), sample));
        codecs.add(trainPQ(2, train, 13));
        codecs.add(new RQ("RQ2", 2));
        codecs.add(new RQ("RQ4", 4));

        // How much does the shrink fallback lose against an exact search of the 56881-point codebook?
        E8Codec shrink = (E8Codec) codecs.get(4);
        E8Codec exactBook = new E8Codec("E8-56881x", shrink.scale(), 10, 56881, e8Book56881);
        System.out.printf("E8-56881 on the tuning sample: shrink fallback MSE %.5f, exact codebook search MSE %.5f%n",
                mse(shrink, sample), mse(exactBook, sample));

        for (Codec c : codecs) {
            overloads.reset();
            blocks.reset();
            double[][] dec = new double[n][];
            double err = IntStream.range(0, n).parallel().mapToDouble(j -> {
                double[] o = new double[D];
                c.code(u[j], o);
                for (int i = 0; i < D; i++) o[i] *= rms[j];
                dec[j] = o;
                return d2(base[j], o);
            }).sum();
            double ovl = blocks.sum() == 0 ? 0 : 100.0 * overloads.sum() / blocks.sum();
            // Plain: distance to the reconstruction. Corrected (RaBitQ's estimator): keep |o| and ⟨r̂, ô⟩ per vector
            // and estimate ⟨q, o⟩ ≈ |o| ⟨q, r̂⟩ / ⟨r̂, ô⟩, i.e. score with w = r |o|² / ⟨r, o⟩.
            double[] cPlain = new double[n];
            double[][] wCorr = new double[n][];
            IntStream.range(0, n).parallel().forEach(j -> {
                double[] rj = dec[j];
                double rr = 0, ro = 0;
                for (int i = 0; i < D; i++) { rr += rj[i] * rj[i]; ro += rj[i] * base[j][i]; }
                cPlain[j] = rr;
                double f = ro > 0 ? norm2[j] / ro : 1;
                double[] w = new double[D];
                for (int i = 0; i < D; i++) w[i] = rj[i] * f;
                wCorr[j] = w;
            });
            int[][] got = topK(dec, cPlain, queries);
            int[][] gotCorr = topK(wCorr, norm2, queries);
            // Determinism: hash of all reconstructions, and a sequential re-encode of the first 20000 compared bitwise.
            long hash = 1;
            for (double[] v : dec) for (double x : v) hash = hash * 1_000_003 + Double.doubleToRawLongBits(x);
            boolean same = true;
            double[] seq = new double[D];
            for (int j = 0; j < Math.min(n, 20_000) && same; j++) {
                c.code(u[j], seq);
                for (int i = 0; i < D; i++)
                    if (Double.doubleToRawLongBits(seq[i] * rms[j]) != Double.doubleToRawLongBits(dec[j][i])) same = false;
            }
            // single-thread encode speed
            double[] o = new double[D];
            int reps = Math.min(n, 5000);
            for (int j = 0; j < reps; j++) c.code(u[j], o); // warm
            long t0 = System.nanoTime();
            for (int j = 0; j < reps; j++) c.code(u[j], o);
            double us = (System.nanoTime() - t0) / 1e3 / reps;
            System.out.printf("%-10s %8.3f %6.0f %8.2f %8.2f %9.3f %9.3f %7.2f%% %7.2f %08x %5s%n", c.name(),
                    c.bitsPerDim(), c.bitsPerDim() * D / 8, 10 * Math.log10(signal / err), 6.0206 * c.bitsPerDim(),
                    recall(exact, got), recall(exact, gotCorr), ovl, us, (int) (hash ^ (hash >>> 32)), same ? "yes" : "NO");
        }
    }
}
