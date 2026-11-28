package dev.vexelray.knowledge.encoding;

/**
 * Unsigned variable-length integers: seven bits per byte, least significant group first, high bit set on every byte
 * but the last (LEB128). One to ten bytes for a {@code long}, read as unsigned. Only the shortest encoding of each
 * value is accepted, so every value has exactly one encoding.
 */
public final class Varint {

    /** The most bytes a varint takes. */
    public static final int MAX_BYTES = 10;

    private Varint() {
    }

    /** Appends {@code value}, unsigned. */
    public static void write(ByteWriter out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.writeByte((int) (value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.writeByte((int) value);
    }

    /** The bytes {@link #write} takes for {@code value}. */
    public static int size(long value) {
        int bits = 64 - Long.numberOfLeadingZeros(value);
        return Math.max(1, (bits + 6) / 7);
    }

    /**
     * Reads a varint.
     *
     * @throws MalformedException if it is truncated, longer than {@link #MAX_BYTES}, overflows 64 bits, or is not the
     *                            shortest encoding of its value
     */
    public static long read(ByteReader in) {
        long value = 0;
        for (int i = 0; i < MAX_BYTES; i++) {
            int b = in.readByte();
            if (i == MAX_BYTES - 1 && b > 1) {
                throw new MalformedException("varint overflows 64 bits");
            }
            value |= (long) (b & 0x7F) << (7 * i);
            if ((b & 0x80) == 0) {
                if (b == 0 && i > 0) {
                    throw new MalformedException("varint is not in its shortest form");
                }
                return value;
            }
        }
        throw new MalformedException("varint longer than " + MAX_BYTES + " bytes");
    }

    /**
     * Reads a varint that must be a non-negative {@code int} no larger than {@code max}: a length or a count.
     *
     * @throws MalformedException if it is not
     */
    public static int readLength(ByteReader in, int max) {
        long v = read(in);
        if (v < 0 || v > max) {
            throw new MalformedException("length " + Long.toUnsignedString(v) + " over " + max);
        }
        return (int) v;
    }
}
