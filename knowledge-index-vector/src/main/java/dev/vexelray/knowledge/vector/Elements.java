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
        return Vec.encodedSize(type, dims);
    }

    /** {@code v} encoded: {@link Vec#encoded()}, which defines the format, so the IR's text form can share it. */
    public static byte[] encode(Vec v) {
        return v.encoded();
    }

    /**
     * The vector {@code bytes} encode, of {@code type} and {@code dims}.
     *
     * @throws IllegalArgumentException if the length is wrong or an element or the scale is not a valid value
     */
    public static Vec decode(ElementType type, int dims, byte[] bytes) {
        return Vec.decode(type, dims, bytes);
    }
}
