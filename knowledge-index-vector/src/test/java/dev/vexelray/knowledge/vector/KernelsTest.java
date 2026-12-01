package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §1.3 and §8.1: the kernels give the bits of the one reduction order, at every dimension count; the
 * order matters and is that one; the results are within the order's error of the exact sums; {@code int8} is exact;
 * {@code float16} round-trips; and scores of every mode and element type are pinned to golden bits.
 */
final class KernelsTest {

    static final int[] DIMS = {1, 2, 7, 8, 9, 15, 16, 17, 100, 384, 4096};

    static float[] gaussian(Random r, int n) {
        float[] f = new float[n];
        for (int i = 0; i < n; i++) {
            f[i] = (float) r.nextGaussian();
        }
        return f;
    }

    /** The order as plainly as it can be written: accumulator i mod 8, then the fixed tree. */
    static float reference(float[] terms) {
        float[] s = new float[8];
        for (int i = 0; i < terms.length; i++) {
            s[i % 8] = s[i % 8] + terms[i];
        }
        return ((s[0] + s[4]) + (s[2] + s[6])) + ((s[1] + s[5]) + (s[3] + s[7]));
    }

    @Test
    void theKernelsComputeTheOneOrder() {
        Random r = new Random(1);
        for (int n : DIMS) {
            for (int trial = 0; trial < 20; trial++) {
                float[] a = gaussian(r, n);
                float[] b = gaussian(r, n);
                float ca = 0.37f;
                float cb = 1.9f;
                float[] products = new float[n];
                float[] squares = new float[n];
                float[] scaled = new float[n];
                for (int i = 0; i < n; i++) {
                    products[i] = a[i] * b[i];
                    float d = a[i] - b[i];
                    squares[i] = d * d;
                    float e = ca * a[i] - cb * b[i];
                    scaled[i] = e * e;
                }
                assertEquals(Float.floatToIntBits(reference(products)), Float.floatToIntBits(Kernels.dot(a, b)),
                        "dot at " + n);
                assertEquals(Float.floatToIntBits(reference(squares)), Float.floatToIntBits(Kernels.squaredL2(a, b)),
                        "squared L2 at " + n);
                assertEquals(Float.floatToIntBits(reference(scaled)),
                        Float.floatToIntBits(Kernels.squaredL2Scaled(a, ca, b, cb)), "scaled squared L2 at " + n);
            }
        }
    }

    @Test
    void theOrderMattersAndIsThisOne() {
        // Products 1e8, 1, 0, 0, −1e8, 0, 0, 0: lanes 0 and 4 cancel before 1 is added, so the answer is 1. Summed
        // left to right, 1e8 + 1 rounds to 1e8 and the answer is 0, as it is summed pairwise.
        float[] a = {1e8f, 1, 0, 0, -1e8f, 0, 0, 0};
        float[] ones = {1, 1, 1, 1, 1, 1, 1, 1};
        assertEquals(1f, Kernels.dot(a, ones));
        float sequential = 0;
        for (float x : a) {
            sequential += x;
        }
        assertEquals(0f, sequential, "the example must tell orders apart");
        // In the tail too: element 8 goes into accumulator 0, element 12 into accumulator 4.
        float[] b = new float[13];
        b[8] = 1e8f;
        b[9] = 1;
        b[12] = -1e8f;
        assertEquals(1f, Kernels.dot(b, new float[] {1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1}));
        // Lane 0 + lane 4 before lane 2: (1e8 + −1e8) + 1 = 1, where (1e8 + 1) + −1e8 would be 0.
        float[] c = {1e8f, 0, 1, 0, -1e8f, 0, 0, 0};
        assertEquals(1f, Kernels.dot(c, ones));
    }

    @Test
    void resultsAreWithinTheOrdersErrorOfTheExactSum() {
        Random r = new Random(2);
        double u = Math.ulp(1f) / 2;                        // the unit roundoff of float32
        for (int n : DIMS) {
            for (int trial = 0; trial < 10; trial++) {
                float[] a = gaussian(r, n);
                float[] b = gaussian(r, n);
                BigDecimal exact = BigDecimal.ZERO;
                double magnitude = 0;
                for (int i = 0; i < n; i++) {
                    BigDecimal p = new BigDecimal(a[i]).multiply(new BigDecimal(b[i]));
                    exact = exact.add(p);
                    magnitude += Math.abs((double) a[i] * b[i]);
                }
                // One rounding per product, ⌈n/8⌉ − 1 per accumulator, three to combine.
                double bound = ((n + 7) / 8 + 3) * u * magnitude * 1.01;
                double error = new BigDecimal(Kernels.dot(a, b)).subtract(exact).abs()
                        .round(MathContext.DECIMAL64).doubleValue();
                assertTrue(error <= bound, "dot at " + n + ": error " + error + " over " + bound);
            }
        }
    }

    @Test
    void int8IsExact() {
        Random r = new Random(3);
        for (int n : DIMS) {
            byte[] a = new byte[n];
            byte[] b = new byte[n];
            r.nextBytes(a);
            r.nextBytes(b);
            long dot = 0;
            long l2 = 0;
            for (int i = 0; i < n; i++) {
                dot += (long) a[i] * b[i];
                l2 += (long) (a[i] - b[i]) * (a[i] - b[i]);
            }
            assertEquals(dot, Kernels.dot(a, b));
            assertEquals(l2, Kernels.squaredL2(a, b));
        }
        // The extremes at the most dimensions stay within int.
        byte[] lo = new byte[Vec.MAX_DIMENSIONS];
        byte[] hi = new byte[Vec.MAX_DIMENSIONS];
        java.util.Arrays.fill(lo, Byte.MIN_VALUE);
        java.util.Arrays.fill(hi, Byte.MAX_VALUE);
        assertEquals(4096L * 128 * 128, Kernels.squaredNorm(lo));
        assertEquals(4096L * 255 * 255, Kernels.squaredL2(lo, hi));
    }

    @Test
    void scoresMeanWhatTheModesSay() {
        Vec a = Vec.float32(1, 2, 3);
        Vec b = Vec.float32(4, 5, 6);
        assertEquals(32f, Scoring.score(ScoreMode.DOT, a, b));
        assertEquals(5f, Scoring.score(ScoreMode.L2, Vec.float32(0, 0), Vec.float32(3, 4)));
        assertEquals(0.2f, Scoring.coefficient(Vec.float32(3, 4)));
        // Same direction, different lengths: cosine 1 and l2_unit 0 to the last bit or so; dot sees the length.
        Vec x = Vec.float32(3, 4);
        Vec twice = Vec.float32(6, 8);
        assertEquals(1f, Scoring.score(ScoreMode.COSINE, x, twice), Math.ulp(1f));
        assertEquals(0f, Scoring.score(ScoreMode.L2_UNIT, x, twice), 1e-6f);
        assertEquals(2f, Scoring.score(ScoreMode.L2_UNIT, x, Vec.float32(-3, -4)), Math.ulp(2f));
        assertTrue(Scoring.score(ScoreMode.DOT, x, twice) > Scoring.score(ScoreMode.DOT, x, x));
        // A zero vector: coefficient 0, a dot and an l2, no direction.
        Vec zero = Vec.float32(0, 0);
        assertEquals(0f, Scoring.coefficient(zero));
        assertEquals(0f, Scoring.score(ScoreMode.DOT, zero, x));
        assertEquals(5f, Scoring.score(ScoreMode.L2, zero, x));
        assertTrue(Float.isNaN(Scoring.score(ScoreMode.COSINE, zero, x)));
        assertTrue(Float.isNaN(Scoring.score(ScoreMode.L2_UNIT, x, zero)));
        // int8: the scales applied once; equal scales keep l2 exact.
        Vec p = Vec.int8(0.5f, (byte) 3, (byte) 4);
        Vec q = Vec.int8(0.25f, (byte) 6, (byte) 8);
        assertEquals((3 * 6 + 4 * 8) * 0.5f * 0.25f, Scoring.score(ScoreMode.DOT, p, q));
        assertEquals(5f * 0.5f, Scoring.score(ScoreMode.L2, p, Vec.int8(0.5f, (byte) 0, (byte) 0)));
        assertEquals(0.4f, Scoring.coefficient(p));
        assertEquals(1f, Scoring.score(ScoreMode.COSINE, p, q), Math.ulp(1f));
        // Similarities rank high first, distances low first.
        assertTrue(Scoring.better(ScoreMode.COSINE, 0.9f, 0.1f) && Scoring.better(ScoreMode.L2, 0.1f, 0.9f));
        assertThrows(IllegalArgumentException.class, () -> Scoring.score(ScoreMode.DOT, a, Vec.float32(1, 2)));
        assertThrows(IllegalArgumentException.class, () -> Scoring.score(ScoreMode.DOT, a,
                Vec.float16Rounded(1, 2, 3)));
    }

    static Vec random(ElementType t, Random r, int dims) {
        return switch (t) {
            case FLOAT32 -> Vec.float32(gaussian(r, dims));
            case FLOAT16 -> Vec.float16Rounded(gaussian(r, dims));
            case INT8 -> {
                byte[] b = new byte[dims];
                for (int i = 0; i < dims; i++) {
                    b[i] = (byte) (r.nextInt(256) - 128);
                }
                yield Vec.int8(0.0078125f + r.nextInt(5) / 1024f, b);
            }
        };
    }

    /**
     * The bits of every mode for one pair of 384-dimension vectors of each element type, from {@link Random}'s
     * specified sequence: any change of order, rounding or formula shows here. Each row is the coefficient of the
     * first vector, then dot, cosine, l2 and l2_unit.
     */
    @Test
    void scoresArePinnedToGoldenBits() {
        int[][] golden = {
                {0x3d66c91b, 0xc1e7d9e4, 0xbdac8c4a, 0x41dae271, 0x3fbc7da3},
                {0x3d4ea8c8, 0x4109fa5c, 0x3cb09507, 0x41dfdc29, 0x3fb30ec8},
                {0x3d75f231, 0xc1276d90, 0xbd37e11f, 0x41b1d78d, 0x3fb909b6}};
        for (ElementType t : ElementType.values()) {
            Random r = new Random(4_000 + t.code());
            Vec x = random(t, r, 384);
            Vec y = random(t, r, 384);
            int[] want = golden[t.ordinal()];
            assertEquals(want[0], Float.floatToIntBits(Scoring.coefficient(x)), t + " coefficient");
            for (ScoreMode m : ScoreMode.values()) {
                assertEquals(want[1 + m.ordinal()], Float.floatToIntBits(Scoring.score(m, x, y)), t + " " + m);
            }
        }
    }

    @Test
    void float16RoundTripsAndWidensExactly() {
        int finite = 0;
        for (int bits = 0; bits < 1 << 16; bits++) {
            float f = Float.float16ToFloat((short) bits);
            if (Float.isFinite(f)) {
                finite++;
                Vec v = Vec.float16((short) bits);
                assertEquals(f, v.widened()[0]);
                assertEquals((short) bits, Vec.float16Rounded(f).float16Bits()[0]);
            } else {
                short s = (short) bits;
                assertThrows(IllegalArgumentException.class, () -> Vec.float16(s));
            }
        }
        assertEquals(63_488, finite, "every binary16 value but infinities and NaNs");
        // Rounding is to nearest, ties to even: 1 + 2⁻¹¹ is halfway between 1 and 1 + 2⁻¹⁰.
        assertEquals(1f, Vec.float16Rounded(1 + 0x1p-11f).widened()[0]);
        assertEquals(1 + 0x1p-9f, Vec.float16Rounded(1 + 0x1.8p-10f).widened()[0]);
    }

    @Test
    void elementsRoundTripAndAreChecked() {
        Random r = new Random(5);
        for (ElementType t : ElementType.values()) {
            for (int n : DIMS) {
                Vec v = random(t, r, n);
                byte[] bytes = Elements.encode(v);
                assertEquals(Elements.size(t, n), bytes.length);
                assertEquals(v, Elements.decode(t, n, bytes));
            }
        }
        // Little-endian, the scale first for int8.
        assertArrayEquals(new byte[] {0, 0, (byte) 0x80, 0x3f}, Elements.encode(Vec.float32(1)));
        assertArrayEquals(new byte[] {0, 0x3c}, Elements.encode(Vec.float16Rounded(1)));
        assertArrayEquals(new byte[] {0, 0, 0, 0x3f, -2}, Elements.encode(Vec.int8(0.5f, (byte) -2)));
        assertThrows(IllegalArgumentException.class, () -> Elements.decode(ElementType.FLOAT32, 2, new byte[7]));
        assertThrows(IllegalArgumentException.class, () -> Elements.decode(ElementType.FLOAT32, 1,
                new byte[] {0, 0, (byte) 0x80, 0x7f}), "an infinity");
        assertThrows(IllegalArgumentException.class, () -> Elements.decode(ElementType.INT8, 1, new byte[5]),
                "a zero scale");
        assertThrows(IllegalArgumentException.class, () -> Vec.float32(new float[Vec.MAX_DIMENSIONS + 1]));
        assertThrows(IllegalArgumentException.class, () -> Vec.float32());
        assertThrows(IllegalArgumentException.class, () -> Vec.float32(Float.NaN));
    }
}
