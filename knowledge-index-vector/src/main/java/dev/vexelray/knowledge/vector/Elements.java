package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Vec;

/**
 * A vector's elements as stored (slice 4 plan §7.3): little-endian, the element type and dimension count known from
 * the space, so neither is stored.
 *
 * <table>
 *   <caption>Encodings</caption>
 *   <tr><th>Type</th><th>Bytes</th></tr>
 *   <tr><td>{@code float32}</td><td>4 per element, the binary32 bits</td></tr>
 *   <tr><td>{@code float16}</td><td>2 per element, the binary16 bits</td></tr>
 *   <tr><td>{@code int8}</td><td>the scale's binary32 bits (4), then 1 per element</td></tr>
 * </table>
 */
public final class Elements {

    private Elements() {
    }

    /** The bytes the elements of a {@code type} vector of {@code dims} dimensions take. */
    public static int size(ElementType type, int dims) {
        return (type == ElementType.INT8 ? 4 : 0) + dims * type.bytes();
    }

    /** {@code v} encoded. */
    public static byte[] encode(Vec v) {
        byte[] out = new byte[size(v.type(), v.dims())];
        switch (v.type()) {
            case FLOAT32 -> {
                float[] f = v.float32Values();
                for (int i = 0; i < f.length; i++) {
                    putInt(out, 4 * i, Float.floatToRawIntBits(f[i]));
                }
            }
            case FLOAT16 -> {
                short[] h = v.float16Bits();
                for (int i = 0; i < h.length; i++) {
                    out[2 * i] = (byte) h[i];
                    out[2 * i + 1] = (byte) (h[i] >>> 8);
                }
            }
            case INT8 -> {
                putInt(out, 0, Float.floatToRawIntBits(v.scale()));
                System.arraycopy(v.int8Values(), 0, out, 4, v.dims());
            }
        }
        return out;
    }

    /**
     * The vector {@code bytes} encode, of {@code type} and {@code dims}.
     *
     * @throws IllegalArgumentException if the length is wrong or an element or the scale is not a valid value
     */
    public static Vec decode(ElementType type, int dims, byte[] bytes) {
        if (bytes.length != size(type, dims)) {
            throw new IllegalArgumentException("a " + type + "[" + dims + "] vector is " + size(type, dims)
                    + " bytes, not " + bytes.length);
        }
        return switch (type) {
            case FLOAT32 -> {
                float[] f = new float[dims];
                for (int i = 0; i < dims; i++) {
                    f[i] = Float.intBitsToFloat(getInt(bytes, 4 * i));
                }
                yield Vec.float32(f);
            }
            case FLOAT16 -> {
                short[] h = new short[dims];
                for (int i = 0; i < dims; i++) {
                    h[i] = (short) ((bytes[2 * i] & 0xFF) | (bytes[2 * i + 1] << 8));
                }
                yield Vec.float16(h);
            }
            case INT8 -> {
                byte[] b = new byte[dims];
                System.arraycopy(bytes, 4, b, 0, dims);
                yield Vec.int8(Float.intBitsToFloat(getInt(bytes, 0)), b);
            }
        };
    }

    private static void putInt(byte[] out, int at, int v) {
        out[at] = (byte) v;
        out[at + 1] = (byte) (v >>> 8);
        out[at + 2] = (byte) (v >>> 16);
        out[at + 3] = (byte) (v >>> 24);
    }

    private static int getInt(byte[] in, int at) {
        return (in[at] & 0xFF) | (in[at + 1] & 0xFF) << 8 | (in[at + 2] & 0xFF) << 16 | (in[at + 3] & 0xFF) << 24;
    }
}
