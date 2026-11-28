package dev.vexelray.knowledge.encoding;

import java.util.Arrays;

/**
 * Reads big-endian values from a range of a byte array. Reading past the range throws {@link MalformedException},
 * since every caller is decoding bytes it did not write in this process.
 */
public final class ByteReader {

    private final byte[] buf;
    private final int limit;
    private int pos;

    public ByteReader(byte[] buf) {
        this(buf, 0, buf.length);
    }

    public ByteReader(byte[] buf, int offset, int limit) {
        if (offset < 0 || limit > buf.length || offset > limit) {
            throw new IndexOutOfBoundsException(offset + ".." + limit + " of " + buf.length);
        }
        this.buf = buf;
        this.pos = offset;
        this.limit = limit;
    }

    public int position() {
        return pos;
    }

    public int remaining() {
        return limit - pos;
    }

    public boolean hasRemaining() {
        return pos < limit;
    }

    public int readByte() {
        need(1);
        return buf[pos++] & 0xFF;
    }

    /** The next byte, without consuming it. */
    public int peekByte() {
        need(1);
        return buf[pos] & 0xFF;
    }

    public int readInt() {
        need(4);
        int v = (buf[pos] & 0xFF) << 24 | (buf[pos + 1] & 0xFF) << 16 | (buf[pos + 2] & 0xFF) << 8 | buf[pos + 3] & 0xFF;
        pos += 4;
        return v;
    }

    public long readLong() {
        long high = readInt() & 0xFFFF_FFFFL;
        return high << 32 | readInt() & 0xFFFF_FFFFL;
    }

    public byte[] readBytes(int n) {
        if (n < 0) {
            throw new MalformedException("negative length " + n);
        }
        need(n);
        byte[] out = Arrays.copyOfRange(buf, pos, pos + n);
        pos += n;
        return out;
    }

    public void skip(int n) {
        need(n);
        pos += n;
    }

    private void need(int n) {
        if (n > limit - pos) {
            throw new MalformedException("needs " + n + " bytes at " + pos + ", has " + (limit - pos));
        }
    }
}
