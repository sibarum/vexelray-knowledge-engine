package dev.vexelray.knowledge.vector;

/**
 * The reference kernels, in the one reduction order every kernel must follow (slice 4 plan §4, architecture.md §17
 * Q13), so the same inputs give the same bits on every machine and in every build.
 *
 * <p><b>The order, for {@code float}:</b> eight accumulators; element <i>i</i>'s term goes into accumulator
 * <i>i</i> mod 8, in increasing <i>i</i>; each term and each sum is rounded to {@code float32} (Java never fuses a
 * multiply and an add unless asked to with {@code Math.fma}, which nothing here does); the accumulators are then
 * combined as {@code (0+4, 1+5, 2+6, 3+7)}, then {@code (0+2, 1+3)}, then {@code (0+1)}. That is the order an
 * eight-lane SIMD loop with a halving horizontal reduction computes, so such a kernel can reproduce these bits; any
 * kernel that does not, on any input, is wrong.
 *
 * <p><b>For {@code int8}:</b> sums are exact in {@code int}, so their order does not matter. With at most
 * {@value dev.vexelray.knowledge.api.vector.Vec#MAX_DIMENSIONS} dimensions no sum overflows: a product is at most
 * 128², a squared difference at most 255², and 4,096 × 255² is below 2³¹.
 *
 * <p>Every method takes arrays of equal length; the scoring layer ({@link Scoring}) checks that.
 */
public final class Kernels {

    private Kernels() {
    }

    /** Σ a[i]·b[i], in the fixed order. */
    public static float dot(float[] a, float[] b) {
        float s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0, s6 = 0, s7 = 0;
        int n = a.length;
        int i = 0;
        for (; i + 8 <= n; i += 8) {
            s0 += a[i] * b[i];
            s1 += a[i + 1] * b[i + 1];
            s2 += a[i + 2] * b[i + 2];
            s3 += a[i + 3] * b[i + 3];
            s4 += a[i + 4] * b[i + 4];
            s5 += a[i + 5] * b[i + 5];
            s6 += a[i + 6] * b[i + 6];
            s7 += a[i + 7] * b[i + 7];
        }
        // The tail: element i into accumulator i mod 8, here i mod 8 = i − (n rounded down to 8).
        int r = n - i;
        if (r > 0) s0 += a[i] * b[i];
        if (r > 1) s1 += a[i + 1] * b[i + 1];
        if (r > 2) s2 += a[i + 2] * b[i + 2];
        if (r > 3) s3 += a[i + 3] * b[i + 3];
        if (r > 4) s4 += a[i + 4] * b[i + 4];
        if (r > 5) s5 += a[i + 5] * b[i + 5];
        if (r > 6) s6 += a[i + 6] * b[i + 6];
        return combine(s0, s1, s2, s3, s4, s5, s6, s7);
    }

    /** Σ a[i]², in the fixed order. */
    public static float squaredNorm(float[] a) {
        return dot(a, a);
    }

    /** Σ (a[i] − b[i])², each difference rounded to {@code float32}, in the fixed order. */
    public static float squaredL2(float[] a, float[] b) {
        float s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0, s6 = 0, s7 = 0;
        int n = a.length;
        int i = 0;
        float d;
        for (; i + 8 <= n; i += 8) {
            d = a[i] - b[i];
            s0 += d * d;
            d = a[i + 1] - b[i + 1];
            s1 += d * d;
            d = a[i + 2] - b[i + 2];
            s2 += d * d;
            d = a[i + 3] - b[i + 3];
            s3 += d * d;
            d = a[i + 4] - b[i + 4];
            s4 += d * d;
            d = a[i + 5] - b[i + 5];
            s5 += d * d;
            d = a[i + 6] - b[i + 6];
            s6 += d * d;
            d = a[i + 7] - b[i + 7];
            s7 += d * d;
        }
        float[] t = new float[8];
        for (int k = 0; i + k < n; k++) {
            d = a[i + k] - b[i + k];
            t[k] = d * d;
        }
        return combine(s0 + t[0], s1 + t[1], s2 + t[2], s3 + t[3], s4 + t[4], s5 + t[5], s6 + t[6], s7 + t[7]);
    }

    /**
     * Σ (ca·a[i] − cb·b[i])²: each product, difference and square rounded to {@code float32}, in the fixed order. The
     * squared distance between two vectors' directions when {@code ca} and {@code cb} are their coefficients.
     */
    public static float squaredL2Scaled(float[] a, float ca, float[] b, float cb) {
        float[] s = new float[8];
        int n = a.length;
        for (int i = 0; i < n; i++) {
            float d = ca * a[i] - cb * b[i];
            s[i & 7] += d * d;
        }
        return combine(s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7]);
    }

    /** The fixed combination of the eight accumulators. */
    static float combine(float s0, float s1, float s2, float s3, float s4, float s5, float s6, float s7) {
        float t0 = s0 + s4;
        float t1 = s1 + s5;
        float t2 = s2 + s6;
        float t3 = s3 + s7;
        float u0 = t0 + t2;
        float u1 = t1 + t3;
        return u0 + u1;
    }

    /** Σ a[i]·b[i], exactly. */
    public static int dot(byte[] a, byte[] b) {
        int s = 0;
        for (int i = 0; i < a.length; i++) {
            s += a[i] * b[i];
        }
        return s;
    }

    /** Σ a[i]², exactly. */
    public static int squaredNorm(byte[] a) {
        return dot(a, a);
    }

    /** Σ (a[i] − b[i])², exactly. */
    public static int squaredL2(byte[] a, byte[] b) {
        int s = 0;
        for (int i = 0; i < a.length; i++) {
            int d = a[i] - b[i];
            s += d * d;
        }
        return s;
    }
}
