public class Delta {
    // min over points of (max over the three partitions of distance to own cell boundary), in units of s (cell area s^2)
    public static void main(String[] a) {
        double s = 1, A = s * Math.sqrt(2 / Math.sqrt(3)), H = A * Math.sqrt(3) / 2;
        double[][] hexOff = {{0, 0}, {A / 2, H / 3}, {A, 2 * H / 3}};
        int N = 1500; double sq = 9, hx = 9;
        for (int i = 0; i < N; i++) for (int j = 0; j < N; j++) {
            double x = 3.0 * i / N, y = 3.0 * j / N, bs = 0, bh = 0;
            for (int k = 0; k < 3; k++) {
                double u = x + k / 3.0, v = y + k / 3.0;
                double du = Math.abs(u - Math.rint(u)), dv = Math.abs(v - Math.rint(v));
                bs = Math.max(bs, Math.min(du, dv));
                bh = Math.max(bh, hexSeam(x - hexOff[k][0], y - hexOff[k][1], A, H));
            }
            sq = Math.min(sq, bs); hx = Math.min(hx, bh);
        }
        System.out.printf("square triple delta=%.4f s, hex triple delta=%.4f s%n", sq, hx);
    }
    static double hexSeam(double x, double y, double a, double h) {
        double v = y / h, u = x / a - v / 2; long i0 = (long) Math.floor(u), j0 = (long) Math.floor(v);
        double bd = 1e9, px = 0, py = 0;
        for (int di = 0; di <= 1; di++) for (int dj = 0; dj <= 1; dj++) {
            double qx = (i0 + di) * a + (j0 + dj) * a / 2, qy = (j0 + dj) * h, d = (x - qx) * (x - qx) + (y - qy) * (y - qy);
            if (d < bd) { bd = d; px = qx; py = qy; }
        }
        double[][] nb = {{a, 0}, {-a, 0}, {a / 2, h}, {-a / 2, -h}, {-a / 2, h}, {a / 2, -h}};
        double best = 1e9;
        for (double[] o : nb) { double qx = px + o[0], qy = py + o[1]; best = Math.min(best, ((x - qx) * (x - qx) + (y - qy) * (y - qy) - bd) / (2 * a)); }
        return best;
    }
}
