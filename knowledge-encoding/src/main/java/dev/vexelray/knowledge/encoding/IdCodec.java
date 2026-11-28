package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.Id;

/**
 * Entity IDs as their 96-bit form: 12 bytes, big-endian, which already orders as {@link Id#compareTo} does. Files
 * written in this format hold only 96-bit IDs; a later 128-bit format reads them as zero-padded (architecture.md
 * §3.4), and is a new format version, never a change to this one.
 */
public final class IdCodec {

    /** Bytes per encoded ID. */
    public static final int BYTES = 12;

    private IdCodec() {
    }

    /**
     * Appends the ID's 12 bytes.
     *
     * @throws IllegalArgumentException if the ID does not fit in 96 bits
     */
    public static void write(ByteWriter out, Id id) {
        if (!id.fitsIn96Bits()) {
            throw new IllegalArgumentException("not a 96-bit ID: " + id);
        }
        out.writeLong(id.high());
        out.writeInt((int) (id.low() >>> 32));
    }

    /** Reads 12 bytes as an ID, zero-padded to the 128-bit form. */
    public static Id read(ByteReader in) {
        long high = in.readLong();
        long low = (in.readInt() & 0xFFFF_FFFFL) << 32;
        return new Id(high, low);
    }

    /** The ID's 12 bytes. */
    public static byte[] toBytes(Id id) {
        ByteWriter out = new ByteWriter(BYTES);
        write(out, id);
        return out.toByteArray();
    }

    /** The ID in exactly 12 bytes. */
    public static Id fromBytes(byte[] bytes) {
        if (bytes.length != BYTES) {
            throw new MalformedException("an ID is " + BYTES + " bytes, not " + bytes.length);
        }
        return read(new ByteReader(bytes));
    }
}
