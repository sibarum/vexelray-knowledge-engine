package dev.vexelray.knowledge.encoding;

import java.util.Arrays;
import java.util.zip.CRC32C;

/**
 * Checksummed framing for records in files: the log's records now, segment blocks and manifests later.
 *
 * <pre>
 * length    varint: bytes of type and payload, at least 1
 * crc       4 bytes, big-endian: CRC32C of the length's bytes, the type and the payload
 * type      1 byte: what the payload is, as the file's format defines it
 * payload   length − 1 bytes
 * </pre>
 *
 * The checksum covers the length, so a damaged length is caught as surely as a damaged payload. Reading tells three
 * outcomes apart: a whole frame, a frame cut short by the end of the bytes (a torn tail after a crash), and a frame
 * whose bytes are there but wrong. What to do about each is the caller's decision.
 */
public final class Frames {

    private Frames() {
    }

    /** The outcome of reading a frame. */
    public sealed interface Read {
    }

    /**
     * A whole frame whose checksum matches.
     *
     * @param type    the frame's type byte
     * @param payload its payload
     * @param end     the offset just past it, where the next frame starts
     */
    public record Frame(int type, byte[] payload, int end) implements Read {

        @Override
        public boolean equals(Object o) {
            return o instanceof Frame f && type == f.type && end == f.end && Arrays.equals(payload, f.payload);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * type + end) + Arrays.hashCode(payload);
        }
    }

    /** The bytes end inside the frame: everything there so far may be right, but it is incomplete. */
    public record Truncated() implements Read {
    }

    /**
     * The frame's bytes are present and wrong: a bad checksum, an impossible length, or a malformed length varint.
     *
     * @param why what is wrong
     */
    public record Corrupt(String why) implements Read {
    }

    /**
     * Appends a frame.
     *
     * @param type    0 to 255
     * @param payload the payload, any length the reader's limit allows
     */
    public static void write(ByteWriter out, int type, byte[] payload) {
        if (type < 0 || type > 0xFF) {
            throw new IllegalArgumentException("frame type " + type);
        }
        int start = out.size();
        Varint.write(out, 1L + payload.length);
        int lengthEnd = out.size();
        out.writeInt(0);
        out.writeByte(type);
        out.writeBytes(payload);
        CRC32C crc = new CRC32C();
        crc.update(out.array(), start, lengthEnd - start);
        crc.update(out.array(), lengthEnd + 4, out.size() - lengthEnd - 4);
        out.setInt(lengthEnd, (int) crc.getValue());
    }

    /** The bytes {@link #write} takes for a payload of {@code payloadLength}. */
    public static int size(int payloadLength) {
        return Varint.size(1L + payloadLength) + 4 + 1 + payloadLength;
    }

    /**
     * Reads the frame at {@code offset}, where the bytes end at {@code limit}.
     *
     * @param maxPayload the largest payload the caller accepts; a longer length is {@link Corrupt}
     */
    public static Read read(byte[] bytes, int offset, int limit, int maxPayload) {
        ByteReader in = new ByteReader(bytes, offset, limit);
        long length = 0;
        int lengthBytes = 0;
        while (true) {                       // the varint by hand, to tell a short one from a malformed one
            if (!in.hasRemaining()) {
                return new Truncated();
            }
            int b = in.readByte();
            if (lengthBytes == Varint.MAX_BYTES - 1 && b > 1) {
                return new Corrupt("length overflows 64 bits");
            }
            length |= (long) (b & 0x7F) << (7 * lengthBytes);
            lengthBytes++;
            if ((b & 0x80) == 0) {
                if (b == 0 && lengthBytes > 1) {
                    return new Corrupt("length is not in its shortest form");
                }
                break;
            }
        }
        if (length < 1 || length - 1 > maxPayload) {
            return new Corrupt("length " + Long.toUnsignedString(length));
        }
        int body = (int) length;
        if (in.remaining() < 4 + body) {
            return new Truncated();
        }
        int expected = in.readInt();
        int bodyStart = in.position();
        CRC32C crc = new CRC32C();
        crc.update(bytes, offset, lengthBytes);
        crc.update(bytes, bodyStart, body);
        if ((int) crc.getValue() != expected) {
            return new Corrupt("checksum mismatch at " + offset);
        }
        int type = in.readByte();
        byte[] payload = in.readBytes(body - 1);
        return new Frame(type, payload, in.position());
    }
}
