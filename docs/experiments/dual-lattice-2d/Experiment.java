import java.util.*;

/**
 * Dual-lattice idea, experiment 1 (and 2): in 2D, how many true neighbour pairs (0 < dist <= r) are split by
 * BOTH partitions of a pair, and how many are missed when each query searches only the partition it sits deepest in.
 *
 * Coordinates are integers over D = 1e9 in [0,1)^2, so rational data and rational seams compare exactly.
 * Partitions have equal mean cell area s^2.
 */
public class Experiment {
    static final long D = 1_000_000_000L;
    static final double PHI1 = (Math.sqrt(5) - 1) / 2; // phi - 1

    // ---------------- data ----------------
    static long[][] uniform(int n, Random rnd) {
        long[][] p = new long[n][2];
        for (long[] a : p) { a[0] = (long) (rnd.nextDouble() * D); a[1] = (long) (rnd.nextDouble() * D); }
        return p;
    }

    static double[][] centres(Random rnd, int k) {
        double[][] c = new double[k][2];
        for (double[] a : c) { a[0] = 0.1 + 0.8 * rnd.nextDouble(); a[1] = 0.1 + 0.8 * rnd.nextDouble(); }
        return c;
    }

    /** Clustered; each point rounded to a decimal precision drawn from precs with weights. */
    static long[][] clustered(int n, Random rnd, int[] precs, double[] weights) {
        double[][] c = centres(rnd, 50);
        long[][] p = new long[n][2];
        for (long[] a : p) {
            double[] cc = c[rnd.nextInt(c.length)];
            double u = rnd.nextDouble(), acc = 0; int prec = precs[precs.length - 1];
            for (int i = 0; i < precs.length; i++) { acc += weights[i]; if (u < acc) { prec = precs[i]; break; } }
            for (int d = 0; d < 2; d++) {
                double x;
                do { x = cc[d] + 0.02 * rnd.nextGaussian(); } while (x < 0 || x >= 1);
                a[d] = prec == 0 ? (long) (x * D) : Math.round(x * prec) * (D / prec);
                if (a[d] >= D) a[d] = D - D / Math.max(prec, 1);
            }
        }
        return p;
    }

    // ---------------- partitions: cell id + distance to nearest seam (in units of s) ----------------
    interface Partition { String name(); long cell(long x, long y); double seam(long x, long y); }

    static Partition square(long sI, long off, String name) {
        return new Partition() {
            public String name() { return name; }
            public long cell(long x, long y) { return Math.floorDiv(x + off, sI) * 1_000_003L + Math.floorDiv(y + off, sI); }
            public double seam(long x, long y) {
                long rx = Math.floorMod(x + off, sI), ry = Math.floorMod(y + off, sI);
                return Math.min(Math.min(rx, sI - rx), Math.min(ry, sI - ry)) / (double) sI;
            }
        };
    }

    static Partition squarePhi(long sI) {
        double s = sI / (double) D;
        return new Partition() {
            public String name() { return "SQphi"; }
            double f(long v) { return v / (double) D / s - PHI1; }
            public long cell(long x, long y) { return (long) Math.floor(f(x)) * 1_000_003L + (long) Math.floor(f(y)); }
            public double seam(long x, long y) {
                double fx = f(x) - Math.floor(f(x)), fy = f(y) - Math.floor(f(y));
                return Math.min(Math.min(fx, 1 - fx), Math.min(fy, 1 - fy));
            }
        };
    }

    static Partition hex(long sI) { return hex(sI, "HEX", 0, 0, 0); }

    /**
     * Hexagonal (Eisenstein) lattice with cell area s^2, rotated by rotDeg and shifted by (fx*a, fy*h) in lattice units.
     * The deep holes (triangle centroids) are at (1/2, 1/3) and (1, 2/3): the shifts by 1/(1-w) and by its complex
     * conjugate, the two non-zero cosets of the lattice in its index-3 superlattice.
     */
    static Partition hex(long sI, String name, double rotDeg, double fx, double fy) {
        double s = sI / (double) D;
        double a = s * Math.sqrt(2 / Math.sqrt(3)); // cell area a^2 * sqrt(3)/2 = s^2
        double h = a * Math.sqrt(3) / 2;
        double cr = Math.cos(Math.toRadians(-rotDeg)), sr = Math.sin(Math.toRadians(-rotDeg));
        double ox = fx * a, oy = fy * h;
        int[][] nb = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, -1}, {-1, 1}};
        return new Partition() {
            public String name() { return name; }
            double tx(long xl, long yl) { double x0 = xl / (double) D, y0 = yl / (double) D; return cr * x0 - sr * y0 - ox; }
            double ty(long xl, long yl) { double x0 = xl / (double) D, y0 = yl / (double) D; return sr * x0 + cr * y0 - oy; }
            long[] nearest(double x, double y) {
                double v = y / h, u = x / a - v / 2;
                long i0 = (long) Math.floor(u), j0 = (long) Math.floor(v);
                long bi = 0, bj = 0; double bd = Double.MAX_VALUE;
                for (int di = 0; di <= 1; di++) for (int dj = 0; dj <= 1; dj++) {
                    long i = i0 + di, j = j0 + dj;
                    double px = i * a + j * a / 2, py = j * h, d = (x - px) * (x - px) + (y - py) * (y - py);
                    if (d < bd) { bd = d; bi = i; bj = j; }
                }
                return new long[]{bi, bj};
            }
            public long cell(long xl, long yl) {
                long[] p = nearest(tx(xl, yl), ty(xl, yl));
                return p[0] * 1_000_003L + p[1];
            }
            public double seam(long xl, long yl) {
                double x = tx(xl, yl), y = ty(xl, yl);
                long[] p = nearest(x, y);
                double px = p[0] * a + p[1] * a / 2, py = p[1] * h, dp = (x - px) * (x - px) + (y - py) * (y - py);
                double best = Double.MAX_VALUE;
                for (int[] o : nb) {
                    long i = p[0] + o[0], j = p[1] + o[1];
                    double qx = i * a + j * a / 2, qy = j * h, dq = (x - qx) * (x - qx) + (y - qy) * (y - qy);
                    best = Math.min(best, (dq - dp) / (2 * a));
                }
                return best / s;
            }
        };
    }

    /** Per-axis Farey partition of order n: seams at the simple rationals (the mediant tree's seams). */
    static Partition farey(long sI) {
        int target = (int) Math.round(D / (double) sI);
        int n = 1; List<long[]> f;
        while (true) { f = fareySeq(n); if (f.size() - 1 >= target) break; n++; }
        long[] P = new long[f.size()], Q = new long[f.size()];
        for (int i = 0; i < f.size(); i++) { P[i] = f.get(i)[0]; Q[i] = f.get(i)[1]; }
        int order = n, cells = f.size() - 1;
        return new Partition() {
            public String name() { return "FAREY(n=" + order + "," + cells + ")"; }
            int idx(long x) { // largest k with P[k]/Q[k] <= x/D
                int lo = 0, hi = P.length - 1;
                while (lo < hi) { int m = (lo + hi + 1) >>> 1; if (P[m] * D <= x * Q[m]) lo = m; else hi = m - 1; }
                return lo;
            }
            public long cell(long x, long y) { return idx(x) * 1_000_003L + idx(y); }
            double sd(long x) {
                int k = idx(x); double v = x / (double) D;
                double l = v - P[k] / (double) Q[k], r = k + 1 < P.length ? P[k + 1] / (double) Q[k + 1] - v : 1;
                return Math.min(l, r);
            }
            public double seam(long x, long y) { return Math.min(sd(x), sd(y)) / (sI / (double) D); }
        };
    }

    static List<long[]> fareySeq(int n) {
        List<long[]> out = new ArrayList<>();
        long a = 0, b = 1, c = 1, d = n;
        out.add(new long[]{a, b});
        while (c <= n) {
            long k = (n + b) / d, e = k * c - a, g = k * d - b;
            a = c; b = d; c = e; d = g;
            out.add(new long[]{a, b});
        }
        return out;
    }

    // ---------------- pairs ----------------
    /** All index pairs (i<j) with 0 < dist <= r, exact. */
    static int[][] pairs(long[][] p, long rI) {
        HashMap<Long, List<Integer>> grid = new HashMap<>();
        for (int i = 0; i < p.length; i++)
            grid.computeIfAbsent(Math.floorDiv(p[i][0], rI) * 1_000_003L + Math.floorDiv(p[i][1], rI), k -> new ArrayList<>()).add(i);
        IntList A = new IntList(), B = new IntList();
        long r2 = rI * rI;
        for (int i = 0; i < p.length; i++) {
            long cx = Math.floorDiv(p[i][0], rI), cy = Math.floorDiv(p[i][1], rI);
            for (long dx = -1; dx <= 1; dx++) for (long dy = -1; dy <= 1; dy++) {
                List<Integer> l = grid.get((cx + dx) * 1_000_003L + cy + dy);
                if (l == null) continue;
                for (int j : l) {
                    if (j <= i) continue;
                    long ex = p[i][0] - p[j][0], ey = p[i][1] - p[j][1], d2 = ex * ex + ey * ey;
                    if (d2 > 0 && d2 <= r2) { A.add(i); B.add(j); }
                }
            }
        }
        return new int[][]{A.toArray(), B.toArray()};
    }

    static final class IntList {
        int[] a = new int[1024]; int n;
        void add(int v) { if (n == a.length) a = Arrays.copyOf(a, n * 2); a[n++] = v; }
        int[] toArray() { return Arrays.copyOf(a, n); }
    }

    // ---------------- main ----------------
    public static void main(String[] args) {
        int n = 200_000;
        Map<String, long[][]> sets = new LinkedHashMap<>();
        sets.put("uniform, continuous", uniform(n, new Random(1)));
        sets.put("clustered, continuous", clustered(n, new Random(2), new int[]{0}, new double[]{1}));
        sets.put("clustered, rounded 1/1000", clustered(n, new Random(2), new int[]{1000}, new double[]{1}));
        sets.put("clustered, mixed 1/100|1/1000|1/10^4", clustered(n, new Random(2), new int[]{100, 1000, 10000}, new double[]{.2, .4, .4}));

        String[][] combos = {
                {"SQ", "SQhalf"}, {"SQ", "SQphi"}, {"SQ", "HEX"}, {"FAREY", "HEX"}, {"FAREY", "SQphi"},
                {"HEX", "HEXrot30"}, {"HEX", "HEXhole"}, {"HEX", "HEXhole*"},
                {"SQ", "SQthird", "SQ2third"}, {"HEX", "HEXhole", "HEXhole*"}};
        double[] rs = {0.001, 0.003};
        int[] ratios = {5, 10, 20};

        for (var e : sets.entrySet()) {
            long[][] p = e.getValue();
            System.out.println("\n=== " + e.getKey() + " (" + p.length + " points) ===");
            for (double r : rs) {
                long rI = Math.round(r * D);
                int[][] pr = pairs(p, rI);
                int m = pr[0].length;
                for (int ratio : ratios) {
                    long sI = rI * ratio;
                    Map<String, Partition> parts = new LinkedHashMap<>();
                    parts.put("SQ", square(sI, 0, "SQ"));
                    parts.put("SQhalf", square(sI, sI / 2, "SQhalf"));
                    parts.put("SQphi", squarePhi(sI));
                    parts.put("HEX", hex(sI));
                    parts.put("FAREY", farey(sI));
                    parts.put("SQthird", square(sI, sI / 3, "SQthird"));
                    parts.put("SQ2third", square(sI, 2 * sI / 3, "SQ2third"));
                    parts.put("HEXrot30", hex(sI, "HEXrot30", 30, 0, 0));
                    parts.put("HEXhole", hex(sI, "HEXhole", 0, 0.5, 1.0 / 3));   // shift by 1/(1-w)
                    parts.put("HEXhole*", hex(sI, "HEXhole*", 0, 1.0, 2.0 / 3)); // shift by its conjugate
                    Map<String, long[]> cell = new HashMap<>();
                    Map<String, double[]> seam = new HashMap<>();
                    for (var pe : parts.entrySet()) {
                        long[] c = new long[p.length]; double[] sd = new double[p.length];
                        for (int i = 0; i < p.length; i++) { c[i] = pe.getValue().cell(p[i][0], p[i][1]); sd[i] = pe.getValue().seam(p[i][0], p[i][1]); }
                        cell.put(pe.getKey(), c); seam.put(pe.getKey(), sd);
                    }
                    StringBuilder single = new StringBuilder();
                    for (String k : parts.keySet()) {
                        long[] c = cell.get(k); int split = 0;
                        for (int t = 0; t < m; t++) if (c[pr[0][t]] != c[pr[1][t]]) split++;
                        single.append(String.format(" %s=%.4f", k, split / (double) m));
                    }
                    System.out.printf("r=%.3f s=%dr pairs=%d  [%s]%n  split alone:%s%n", r, ratio, m, parts.get("FAREY").name(), single);
                    for (String[] cb : combos) {
                        int k = cb.length, all = 0, routed = 0;
                        long[][] cs = new long[k][]; double[][] ss = new double[k][];
                        for (int q = 0; q < k; q++) { cs[q] = cell.get(cb[q]); ss[q] = seam.get(cb[q]); }
                        for (int t = 0; t < m; t++) {
                            int i = pr[0][t], j = pr[1][t];
                            boolean every = true; int best = 0;
                            for (int q = 0; q < k; q++) {
                                if (cs[q][i] == cs[q][j]) every = false;
                                if (ss[q][i] > ss[best][i]) best = q;
                            }
                            if (every) all++;
                            if (cs[best][i] != cs[best][j]) routed++;
                        }
                        System.out.printf("  %-26s missed by all=%.5f  routed miss=%.5f%n", String.join("+", cb), all / (double) m, routed / (double) m);
                    }
                }
            }
        }
    }
}
