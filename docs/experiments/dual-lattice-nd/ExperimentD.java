import java.util.*;
import java.util.stream.IntStream;

/**
 * Dual-lattice idea, dimension scaling: do the d+1 cosets of A_d in A_d* (the d-dimensional analogue of the hexagonal
 * lattice and its two conjugate deep-hole shifts) keep their advantage over d+1 shifted square grids (Chan's shifts
 * k/(d+1) along the diagonal) as d grows?
 *
 * Pairs are sampled, not enumerated (enumerating within-r pairs needs 3^d cell lookups): a query is a dataset point,
 * its neighbour the query plus a uniform offset in the r-ball, re-rounded to the dataset's precision and kept only if
 * 0 < dist <= r. Each pair index has its own seeded generator, so the run is deterministic in parallel.
 *
 * Square grids use exact integer arithmetic over D = 1e9; A_d uses doubles (its seams are irrational to the data).
 * All partitions have cell volume s^d. Seam distances are in units of s.
 */
public class ExperimentD {
    static final long D = 1_000_000_000L;
    static final int N = 200_000, PAIRS = 400_000;
    static final double R = 0.003;

    // ---------------- datasets ----------------
    record Data(String name, long[][] pts, int[] precs, double[] weights) {}

    static int pickPrec(SplittableRandom rnd, int[] precs, double[] w) {
        double u = rnd.nextDouble(), acc = 0;
        for (int i = 0; i < precs.length; i++) { acc += w[i]; if (u < acc) return precs[i]; }
        return precs[precs.length - 1];
    }

    static long quant(double x, int prec) { return prec == 0 ? Math.round(x * D) : Math.round(x * prec) * (D / prec); }

    static Data data(String name, int d, boolean clustered, int[] precs, double[] w, long seed) {
        SplittableRandom rnd = new SplittableRandom(seed);
        double[][] c = new double[50][d];
        for (double[] cc : c) for (int k = 0; k < d; k++) cc[k] = 0.1 + 0.8 * rnd.nextDouble();
        long[][] p = new long[N][d];
        for (long[] a : p) {
            double[] cc = c[rnd.nextInt(c.length)];
            int prec = pickPrec(rnd, precs, w);
            for (int k = 0; k < d; k++) {
                double x = clustered ? cc[k] + 0.02 * gauss(rnd) : rnd.nextDouble();
                a[k] = quant(x, prec);
            }
        }
        return new Data(name, p, precs, w);
    }

    static double gauss(SplittableRandom rnd) { // Box-Muller
        double u = 1 - rnd.nextDouble(), v = rnd.nextDouble();
        return Math.sqrt(-2 * Math.log(u)) * Math.cos(2 * Math.PI * v);
    }

    /**
     * A neighbour of q at 0 < dist <= r, at the dataset's precision; null if none found. Continuous data: q plus a
     * uniform offset in the r-ball. Rounded data: a grid point near q, uniform over the grid points within r (exact
     * for a single precision; for mixed precisions the precision is drawn by weight first, which is approximate).
     */
    static long[] neighbour(long[] q, Data ds, SplittableRandom rnd) {
        if (ds.precs[0] != 0) return gridNeighbour(q, ds, rnd);
        return ballNeighbour(q, ds, rnd);
    }

    static long[] gridNeighbour(long[] q, Data ds, SplittableRandom rnd) {
        int d = q.length; long rI = Math.round(R * D);
        for (int round = 0; round < 50; round++) {
            int p = pickPrec(rnd, ds.precs, ds.weights);
            long unit = D / p; int K = (int) Math.ceil(R * p) + 1;
            for (int attempt = 0; attempt < 20_000; attempt++) {
                long[] nb = new long[d]; long dist2 = 0;
                for (int k = 0; k < d; k++) {
                    nb[k] = (Math.floorDiv(q[k], unit) + rnd.nextInt(2 * K + 1) - K) * unit;
                    long e = nb[k] - q[k]; dist2 += e * e;
                    if (dist2 > rI * rI) break;
                }
                if (dist2 > 0 && dist2 <= rI * rI) return nb;
            }
        }
        return null;
    }

    static long[] ballNeighbour(long[] q, Data ds, SplittableRandom rnd) {
        int d = q.length; long rI = Math.round(R * D);
        for (int attempt = 0; attempt < 10_000; attempt++) {
            double[] g = new double[d]; double n2 = 0;
            for (int k = 0; k < d; k++) { g[k] = gauss(rnd); n2 += g[k] * g[k]; }
            double rad = R * Math.pow(rnd.nextDouble(), 1.0 / d) / Math.sqrt(n2);
            int prec = pickPrec(rnd, ds.precs, ds.weights);
            long[] nb = new long[d]; long dist2 = 0;
            for (int k = 0; k < d; k++) {
                nb[k] = quant(q[k] / (double) D + g[k] * rad, prec);
                long e = nb[k] - q[k]; dist2 += e * e;
            }
            if (dist2 > 0 && dist2 <= rI * rI) return nb;
        }
        return null;
    }

    // ---------------- square grids shifted by k/(d+1) along the diagonal ----------------
    static boolean sqSame(long[] a, long[] b, long sI, int k) {
        int d = a.length; long M = (long) (d + 1) * sI;
        for (int i = 0; i < d; i++)
            if (Math.floorDiv((d + 1) * a[i] + k * sI, M) != Math.floorDiv((d + 1) * b[i] + k * sI, M)) return false;
        return true;
    }

    static double sqSeam(long[] a, long sI, int k) {
        int d = a.length; long M = (long) (d + 1) * sI; double best = 1;
        for (int i = 0; i < d; i++) {
            long rem = Math.floorMod((d + 1) * a[i] + k * sI, M);
            best = Math.min(best, Math.min(rem, M - rem) / (double) M);
        }
        return best;
    }

    // ---------------- A_d and its glue cosets ----------------
    static final class Ad {
        final int d; final double lambda, s; final double[][] basis, glue;

        Ad(int d, double s) {
            this.d = d; this.s = s;
            lambda = s * Math.pow(d + 1, -1.0 / (2 * d)); // Voronoi volume of A_d is sqrt(d+1)
            basis = new double[d][d + 1];                  // Helmert basis of the sum-zero hyperplane
            for (int k = 1; k <= d; k++) {
                double nrm = Math.sqrt(k * (k + 1.0));
                for (int i = 0; i < k; i++) basis[k - 1][i] = 1 / nrm;
                basis[k - 1][k] = -k / nrm;
            }
            glue = new double[d + 1][d + 1];               // [i] = (i/(d+1) ^ j, -j/(d+1) ^ i), i + j = d + 1
            for (int i = 0; i <= d; i++) {
                int j = d + 1 - i;
                for (int t = 0; t < d + 1; t++) glue[i][t] = t < j ? i / (d + 1.0) : -j / (d + 1.0);
            }
        }

        /** The point in lattice units of A_d (sum-zero coordinates in R^{d+1}). */
        double[] embed(long[] x) {
            double[] z = new double[d + 1];
            for (int k = 0; k < d; k++) {
                double v = x[k] / (double) D / lambda;
                for (int t = 0; t <= k + 1; t++) z[t] += v * basis[k][t];
            }
            return z;
        }

        double[] embed(double[] x) {
            double[] z = new double[d + 1];
            for (int k = 0; k < d; k++) for (int t = 0; t <= k + 1; t++) z[t] += x[k] / lambda * basis[k][t];
            return z;
        }

        /** Nearest A_d point to z - glue[k] (Conway & Sloane ch. 20); returns f, and y = z - glue - f in res. */
        long[] decode(double[] z, int k, double[] res) {
            int n = d + 1; long[] f = new long[n]; long sum = 0;
            for (int t = 0; t < n; t++) { double w = z[t] - glue[k][t]; f[t] = Math.round(w); res[t] = w - f[t]; sum += f[t]; }
            while (sum != 0) {
                int pick = -1;
                for (int t = 0; t < n; t++)
                    if (pick < 0 || (sum > 0 ? res[t] < res[pick] : res[t] > res[pick])) pick = t;
                if (sum > 0) { f[pick]--; res[pick] += 1; sum--; } else { f[pick]++; res[pick] -= 1; sum++; }
            }
            return f;
        }

        /** Distance to the Voronoi cell's boundary, in units of s: (1 - (max y - min y)) / sqrt 2, scaled. */
        double seam(double[] res) {
            double mx = -9, mn = 9;
            for (double v : res) { mx = Math.max(mx, v); mn = Math.min(mn, v); }
            return (1 - (mx - mn)) / Math.sqrt(2) * lambda / s;
        }
    }

    // ---------------- worst-case margin, estimated ----------------
    /** min over points of max over the d+1 partitions of the seam distance; sampled then locally refined (an upper bound). */
    static double[] delta(int d) {
        Ad ad = new Ad(d, 1.0);
        SplittableRandom rnd = new SplittableRandom(99);
        int samples = 200_000, keep = 40;
        PriorityQueue<double[]> best = new PriorityQueue<>((a, b) -> Double.compare(b[d], a[d]));
        double[] out = new double[2];
        for (int fam = 0; fam < 2; fam++) {
            best.clear();
            for (int i = 0; i < samples; i++) {
                double[] x = new double[d + 1];
                for (int k = 0; k < d; k++) x[k] = 4 * rnd.nextDouble();
                x[d] = margin(fam, ad, x);
                best.add(x); if (best.size() > keep) best.poll();
            }
            double m = 9;
            for (double[] x : best) {
                double[] cur = Arrays.copyOf(x, d + 1);
                for (double step = 0.05; step > 1e-5; step *= 0.7)
                    for (int it = 0; it < 200; it++) {
                        double[] y = Arrays.copyOf(cur, d + 1);
                        for (int k = 0; k < d; k++) y[k] += step * (2 * rnd.nextDouble() - 1);
                        y[d] = margin(fam, ad, y);
                        if (y[d] < cur[d]) cur = y;
                    }
                m = Math.min(m, cur[d]);
            }
            out[fam] = m;
        }
        return out;
    }

    static double margin(int fam, Ad ad, double[] x) {
        int d = ad.d; double best = 0;
        if (fam == 0) {
            for (int k = 0; k <= d; k++) {
                double mn = 1;
                for (int i = 0; i < d; i++) { double u = x[i] + k / (d + 1.0); mn = Math.min(mn, Math.abs(u - Math.rint(u))); }
                best = Math.max(best, mn);
            }
        } else {
            double[] z = ad.embed(Arrays.copyOf(x, d)), res = new double[d + 1];
            for (int k = 0; k <= d; k++) { ad.decode(z, k, res); best = Math.max(best, ad.seam(res)); }
        }
        return best;
    }

    // ---------------- main ----------------
    public static void main(String[] args) {
        int[] dims = args.length > 0 ? Arrays.stream(args).mapToInt(Integer::parseInt).toArray() : new int[]{2, 3, 4, 6, 8};
        int[] ratios = {5, 10, 20, 40};
        for (int d : dims) {
            double[] del = delta(d);
            System.out.printf("%n##### d = %d   worst-case margin (estimate, units of s): SQ = %.4f (theory 1/(2(d+1)) = %.4f)   A_d = %.4f%n",
                    d, del[0], 1 / (2.0 * (d + 1)), del[1]);
            List<Data> sets = List.of(
                    data("uniform, continuous", d, false, new int[]{0}, new double[]{1}, 1),
                    data("clustered, continuous", d, true, new int[]{0}, new double[]{1}, 2),
                    data("clustered, rounded 1/1000", d, true, new int[]{1000}, new double[]{1}, 2),
                    data("clustered, mixed 1/100|1/1000|1/10^4", d, true, new int[]{100, 1000, 10000}, new double[]{.2, .4, .4}, 2));
            for (Data ds : sets) {
                long[][] q = new long[PAIRS][], nb = new long[PAIRS][];
                IntStream.range(0, PAIRS).parallel().forEach(t -> {
                    SplittableRandom rnd = new SplittableRandom(0x5eed_0000L + t * 7919L + d);
                    long[] a = ds.pts[rnd.nextInt(N)];
                    q[t] = a; nb[t] = neighbour(a, ds, rnd);
                });
                System.out.printf("  -- %s --%n", ds.name);
                for (int ratio : ratios) {
                    long sI = Math.round(R * D) * ratio;
                    Ad ad = new Ad(d, sI / (double) D);
                    // counters: [0] pairs, [1] SQ0 split, [2] A0 split, [3] SQ all, [4] A all, [5] SQ routed, [6] A routed
                    long[] cnt = IntStream.range(0, PAIRS).parallel().mapToObj(t -> {
                        long[] c = new long[7];
                        if (nb[t] == null) return c;
                        c[0] = 1;
                        boolean sqAll = true, aAll = true; int sqBest = 0, aBest = 0; double sqB = -1, aB = -1;
                        boolean[] sqSplit = new boolean[d + 1], aSplit = new boolean[d + 1];
                        double[] zq = ad.embed(q[t]), zn = ad.embed(nb[t]), rq = new double[d + 1], rn = new double[d + 1];
                        for (int k = 0; k <= d; k++) {
                            sqSplit[k] = !sqSame(q[t], nb[t], sI, k);
                            double ss = sqSeam(q[t], sI, k);
                            if (ss > sqB) { sqB = ss; sqBest = k; }
                            long[] fq = ad.decode(zq, k, rq), fn = ad.decode(zn, k, rn);
                            aSplit[k] = !Arrays.equals(fq, fn);
                            double as = ad.seam(rq);
                            if (as > aB) { aB = as; aBest = k; }
                            sqAll &= sqSplit[k]; aAll &= aSplit[k];
                        }
                        c[1] = sqSplit[0] ? 1 : 0; c[2] = aSplit[0] ? 1 : 0;
                        c[3] = sqAll ? 1 : 0; c[4] = aAll ? 1 : 0;
                        c[5] = sqSplit[sqBest] ? 1 : 0; c[6] = aSplit[aBest] ? 1 : 0;
                        return c;
                    }).reduce(new long[7], (x, y) -> { long[] z = new long[7]; for (int i = 0; i < 7; i++) z[i] = x[i] + y[i]; return z; });
                    double m = cnt[0];
                    System.out.printf("  s=%2dr pairs=%d  one partition split: SQ=%.4f A=%.4f | missed by all %d: SQ=%.5f A=%.5f | routed miss: SQ=%.5f A=%.5f%n",
                            ratio, cnt[0], cnt[1] / m, cnt[2] / m, d + 1, cnt[3] / m, cnt[4] / m, cnt[5] / m, cnt[6] / m);
                }
            }
        }
    }
}
