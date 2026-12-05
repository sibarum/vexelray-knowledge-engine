package dev.vexelray.knowledge.architecture;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;

/**
 * Violations of guard 9 (slice 4 plan §9), planted: a dot product by the Vector API, and by fused multiply-adds.
 * Compiled only because this module's POM adds the incubator module to its test compilation; never loaded or run.
 */
@SuppressWarnings("unused")
final class PlantedSimd {

    private PlantedSimd() {
    }

    static float simd(float[] a, float[] b) {
        FloatVector x = FloatVector.fromArray(FloatVector.SPECIES_PREFERRED, a, 0);
        FloatVector y = FloatVector.fromArray(FloatVector.SPECIES_PREFERRED, b, 0);
        return x.mul(y).reduceLanes(VectorOperators.ADD);
    }

    static float fused(float a, float b, float c) {
        return Math.fma(a, b, c) + StrictMath.fma(a, b, c);
    }
}
