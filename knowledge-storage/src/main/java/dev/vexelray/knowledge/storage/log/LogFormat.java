package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;

/**
 * The log's on-disk format, version {@value #FORMAT_VERSION}.
 *
 * <p>The log is a sequence of segment files, {@code log-<number>.wal}, numbered consecutively. Each is a sequence of
 * {@link Frames} (length, CRC32C, type, payload):
 *
 * <pre>
 * HEADER   magic "VXKL", format version (varint), segment number (8 bytes)   always first, forced before anything
 *                                                                           follows it
 * records  COMMIT, and later types                                           in log order
 * SEAL     segment number (8 bytes), record count (varint)                   last; forced before the next segment
 *                                                                           is created
 * </pre>
 *
 * Every segment but the last is therefore sealed and wholly forced: damage in one is corruption. The last may end in
 * a torn tail, which recovery cuts off.
 */
public final class LogFormat {

    /** The format this build writes and reads. */
    public static final int FORMAT_VERSION = 1;

    /** Frame type of a segment's header. */
    public static final int HEADER = 1;

    /** Frame type of a segment's seal. */
    public static final int SEAL = 2;

    /** Frame type of a commit ({@link CommitRecord}). */
    public static final int COMMIT = 16;

    static final byte[] MAGIC = {'V', 'X', 'K', 'L'};

    /** The header's payload length: magic, a one-byte varint version, the segment number. */
    static final int HEADER_PAYLOAD_BYTES = MAGIC.length + 1 + 8;

    /** A header frame's length on disk. */
    static final int HEADER_FRAME_BYTES = Frames.size(HEADER_PAYLOAD_BYTES);

    private static final String PREFIX = "log-";
    private static final String SUFFIX = ".wal";
    private static final int DIGITS = 16;

    private LogFormat() {
    }

    /** Whether the log reads records of this type. */
    static boolean isRecordType(int type) {
        return type == COMMIT;
    }

    /** The file name of segment {@code number}. */
    public static String segmentName(long number) {
        if (number < 1) {
            throw new IllegalArgumentException("segment " + number);
        }
        String digits = Long.toString(number);
        return PREFIX + "0".repeat(Math.max(0, DIGITS - digits.length())) + digits + SUFFIX;
    }

    /** The segment number in a file name, or -1 if it is not a segment's name. */
    public static long segmentNumber(String name) {
        if (!name.startsWith(PREFIX) || !name.endsWith(SUFFIX)
                || name.length() != PREFIX.length() + DIGITS + SUFFIX.length()) {
            return -1;
        }
        long n = 0;
        for (int i = PREFIX.length(); i < PREFIX.length() + DIGITS; i++) {
            char c = name.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            n = n * 10 + (c - '0');
        }
        return n >= 1 ? n : -1;
    }

    static byte[] header(long segment) {
        ByteWriter out = new ByteWriter(HEADER_PAYLOAD_BYTES);
        out.writeBytes(MAGIC);
        Varint.write(out, FORMAT_VERSION);
        out.writeLong(segment);
        return out.toByteArray();
    }

    /** Checks a header's payload against the segment it should open. */
    static void checkHeader(byte[] payload, long segment) throws LogCorruptedException {
        try {
            ByteReader in = new ByteReader(payload);
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new LogCorruptedException("segment " + segment + " is not a log segment");
                }
            }
            long version = Varint.read(in);
            if (version != FORMAT_VERSION) {
                throw new LogCorruptedException("segment " + segment + " has log format " + version
                        + "; this build reads " + FORMAT_VERSION);
            }
            long number = in.readLong();
            if (number != segment || in.hasRemaining()) {
                throw new LogCorruptedException("segment " + segment + "'s header names segment " + number);
            }
        } catch (MalformedException e) {
            throw new LogCorruptedException("segment " + segment + "'s header: " + e.getMessage());
        }
    }

    static byte[] seal(long segment, long records) {
        ByteWriter out = new ByteWriter(16);
        out.writeLong(segment);
        Varint.write(out, records);
        return out.toByteArray();
    }

    /** Checks a seal's payload against its segment and the records read from it. */
    static void checkSeal(byte[] payload, long segment, long records) throws LogCorruptedException {
        try {
            ByteReader in = new ByteReader(payload);
            long number = in.readLong();
            long count = Varint.read(in);
            if (number != segment || count != records || in.hasRemaining()) {
                throw new LogCorruptedException("segment " + segment + " is sealed as segment " + number + " of "
                        + count + " records, but holds " + records);
            }
        } catch (MalformedException e) {
            throw new LogCorruptedException("segment " + segment + "'s seal: " + e.getMessage());
        }
    }
}
