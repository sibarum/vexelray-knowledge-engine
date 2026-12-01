package dev.vexelray.knowledge.api.vector;

import java.util.Arrays;

/**
 * A vector value: a query vector, or a vector written to or read from an entity's vector set (architecture.md §5.1).
 * Immutable; its elements are of one {@link ElementType}, every one finite, and it has 1 to {@link #MAX_DIMENSIONS}
 * of them. An {@link ElementType#INT8} vector carries its scale: element <i>i</i> stands for {@code scale × v[i]}.
 */
public final class Vec {

    /** The most dimensions a vector may have (slice 4 plan §4). */
    public static final int MAX_DIMENSIONS = 4096;

    private final ElementType type;
    private final float[] f32;
    private final short[] f16;
    private final byte[] i8;
    private final float scale;

    private Vec(ElementType type, float[] f32, short[] f16, byte[] i8, float scale, int dims) {
        if (dims < 1 || dims > MAX_DIMENSIONS) {
            throw new IllegalArgumentException("a vector has 1 to " + MAX_DIMENSIONS + " dimensions, not " + dims);
        }
        this.type = type;
        this.f32 = f32;
        this.f16 = f16;
        this.i8 = i8;
        this.scale = scale;
    }

    /** A {@code float32} vector of {@code values}, copied. */
    public static Vec float32(float... values) {
        for (int i = 0; i < values.length; i++) {
            if (!Float.isFinite(values[i])) {
                throw new IllegalArgumentException("element " + i + " is not finite: " + values[i]);
            }
        }
        return new Vec(ElementType.FLOAT32, values.clone(), null, null, 1f, values.length);
    }

    /** A {@code float16} vector of the binary16 values {@code bits}, copied. */
    public static Vec float16(short... bits) {
        for (int i = 0; i < bits.length; i++) {
            if (!Float.isFinite(Float.float16ToFloat(bits[i]))) {
                throw new IllegalArgumentException("element " + i + " is not finite: bits " + (bits[i] & 0xFFFF));
            }
        }
        return new Vec(ElementType.FLOAT16, null, bits.clone(), null, 1f, bits.length);
    }

    /** A {@code float16} vector of {@code values}, each rounded to the nearest binary16, ties to even. */
    public static Vec float16Rounded(float... values) {
        short[] bits = new short[values.length];
        for (int i = 0; i < values.length; i++) {
            bits[i] = Float.floatToFloat16(values[i]);
        }
        return float16(bits);
    }

    /** An {@code int8} vector of {@code values}, copied, each standing for {@code scale × value}. */
    public static Vec int8(float scale, byte... values) {
        if (!Float.isFinite(scale) || scale <= 0) {
            throw new IllegalArgumentException("an int8 vector's scale is finite and positive, not " + scale);
        }
        return new Vec(ElementType.INT8, null, null, values.clone(), scale, values.length);
    }

    /** Its element type. */
    public ElementType type() {
        return type;
    }

    /** Its number of dimensions. */
    public int dims() {
        return switch (type) {
            case FLOAT32 -> f32.length;
            case FLOAT16 -> f16.length;
            case INT8 -> i8.length;
        };
    }

    /** Its {@code float32} elements, copied. */
    public float[] float32Values() {
        return require(ElementType.FLOAT32).f32.clone();
    }

    /** Its {@code float16} elements' bits, copied. */
    public short[] float16Bits() {
        return require(ElementType.FLOAT16).f16.clone();
    }

    /** Its {@code int8} elements, copied. */
    public byte[] int8Values() {
        return require(ElementType.INT8).i8.clone();
    }

    /** An {@code int8} vector's scale; 1 for the others. */
    public float scale() {
        return scale;
    }

    /**
     * Its elements as {@code float32}: {@code float16} widened exactly, {@code int8} multiplied by the scale (one
     * {@code float32} rounding each).
     */
    public float[] widened() {
        float[] out = new float[dims()];
        for (int i = 0; i < out.length; i++) {
            out[i] = switch (type) {
                case FLOAT32 -> f32[i];
                case FLOAT16 -> Float.float16ToFloat(f16[i]);
                case INT8 -> scale * i8[i];
            };
        }
        return out;
    }

    private Vec require(ElementType t) {
        if (type != t) {
            throw new IllegalStateException("a " + type + " vector, not " + t);
        }
        return this;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Vec v && v.type == type && Arrays.equals(v.f32, f32) && Arrays.equals(v.f16, f16)
                && Arrays.equals(v.i8, i8) && Float.floatToIntBits(v.scale) == Float.floatToIntBits(scale);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * type.hashCode() + Arrays.hashCode(f32) + Arrays.hashCode(f16) + Arrays.hashCode(i8))
                + Float.hashCode(scale);
    }

    @Override
    public String toString() {
        String values = switch (type) {
            case FLOAT32 -> Arrays.toString(f32);
            case FLOAT16 -> Arrays.toString(widened());
            case INT8 -> scale + " × " + Arrays.toString(i8);
        };
        return type.name().toLowerCase(java.util.Locale.ROOT) + values;
    }
}
