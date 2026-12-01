package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;

/**
 * Coefficients and scores (architecture.md §5.1, §5.2), from the {@link Kernels} in their one order, so they are the
 * same bits everywhere. Scores are {@code float32}.
 *
 * <ul>
 *   <li><b>The coefficient</b> c = 1/‖v‖: the norm is the correctly rounded square root of the squared norm
 *       ({@code Math.sqrt} is exact to the last bit), then one {@code float32} division; 0 for a zero vector. For
 *       {@code int8}, ‖v‖ = √(Σ v[i]²) · scale, the sum exact.</li>
 *   <li><b>dot</b>: the kernel's sum; for {@code int8}, the exact sum times the first scale, then the second.</li>
 *   <li><b>cosine</b>: dot · c<sub>a</sub> · c<sub>b</sub>, left to right.</li>
 *   <li><b>l2</b>: √ of the squared distance. For {@code int8} with equal scales, √ of the exact sum, times the
 *       scale; with different scales the elements are widened (one rounding each) and scored as {@code float32}.</li>
 *   <li><b>l2_unit</b>: √ of {@link Kernels#squaredL2Scaled} with the coefficients, over widened elements.</li>
 * </ul>
 *
 * A vector with coefficient 0 has no {@code cosine} or {@code l2_unit} score: {@link #score} answers {@code NaN}, and
 * a search leaves it out.
 */
public final class Scoring {

    private Scoring() {
    }

    /** {@code v}'s coefficient 1/‖v‖, or 0 for a zero vector. */
    public static float coefficient(Vec v) {
        float norm = switch (v.type()) {
            case FLOAT32, FLOAT16 -> (float) Math.sqrt(Kernels.squaredNorm(v.widened()));
            case INT8 -> (float) Math.sqrt(Kernels.squaredNorm(v.int8Values())) * v.scale();
        };
        return norm == 0 ? 0 : 1f / norm;
    }

    /** {@code a} scored against {@code b} in {@code mode}; {@code NaN} where the mode gives a zero vector none. */
    public static float score(ScoreMode mode, Vec a, Vec b) {
        return score(mode, a, coefficient(a), b, coefficient(b));
    }

    /**
     * As {@link #score(ScoreMode, Vec, Vec)}, with the coefficients given: a stored vector's is stored with it.
     *
     * @throws IllegalArgumentException if the vectors' element types or dimensions differ
     */
    public static float score(ScoreMode mode, Vec a, float ca, Vec b, float cb) {
        if (a.type() != b.type() || a.dims() != b.dims()) {
            throw new IllegalArgumentException("vectors of different spaces: " + a.type() + "[" + a.dims() + "] and "
                    + b.type() + "[" + b.dims() + "]");
        }
        boolean int8 = a.type() == ElementType.INT8;
        return switch (mode) {
            case DOT -> dot(a, b, int8);
            case COSINE -> ca == 0 || cb == 0 ? Float.NaN : dot(a, b, int8) * ca * cb;
            case L2 -> int8 && Float.floatToIntBits(a.scale()) == Float.floatToIntBits(b.scale())
                    ? (float) Math.sqrt(Kernels.squaredL2(a.int8Values(), b.int8Values())) * a.scale()
                    : (float) Math.sqrt(Kernels.squaredL2(a.widened(), b.widened()));
            case L2_UNIT -> ca == 0 || cb == 0 ? Float.NaN
                    : (float) Math.sqrt(Kernels.squaredL2Scaled(a.widened(), ca, b.widened(), cb));
        };
    }

    private static float dot(Vec a, Vec b, boolean int8) {
        return int8 ? (float) Kernels.dot(a.int8Values(), b.int8Values()) * a.scale() * b.scale()
                : Kernels.dot(a.widened(), b.widened());
    }

    /**
     * Whether score {@code x} ranks before {@code y} in {@code mode}: higher first for a similarity, lower first for
     * a distance. Equal scores rank by entity ID, which the caller compares.
     */
    public static boolean better(ScoreMode mode, float x, float y) {
        return mode.similarity() ? x > y : x < y;
    }
}
