package dev.vexelray.knowledge.api.vector;

/**
 * The element type of an embedding space's vectors (architecture.md §5.1, slice 4 plan §4). Each has a permanent
 * {@link #code()}, written into the catalog and the vector rows.
 *
 * <table>
 *   <caption>Element types</caption>
 *   <tr><th>Type</th><th>Element</th><th>Scored as</th></tr>
 *   <tr><td>{@link #FLOAT32}</td><td>IEEE 754 binary32</td><td>itself</td></tr>
 *   <tr><td>{@link #FLOAT16}</td><td>IEEE 754 binary16, held as its bits</td><td>widened exactly to binary32</td></tr>
 *   <tr><td>{@link #INT8}</td><td>a signed byte, with one binary32 scale per vector</td><td>exact {@code int}
 *       sums, scaled once at the end, where the arithmetic allows</td></tr>
 * </table>
 */
public enum ElementType {
    FLOAT32(1, 4),
    FLOAT16(2, 2),
    INT8(3, 1);

    private final int code;
    private final int bytes;

    ElementType(int code, int bytes) {
        this.code = code;
        this.bytes = bytes;
    }

    /** The type's permanent code. */
    public int code() {
        return code;
    }

    /** Bytes per element as stored; an {@link #INT8} vector also stores its 4-byte scale. */
    public int bytes() {
        return bytes;
    }

    /** The type of a code. */
    public static ElementType ofCode(int code) {
        for (ElementType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        throw new IllegalArgumentException("no element type has code " + code);
    }
}
