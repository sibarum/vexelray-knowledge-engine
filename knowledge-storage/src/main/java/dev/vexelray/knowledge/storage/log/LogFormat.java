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
 * HEADER   magic "VXKL", format version (varint), segment number (8 bytes),  always first, forced before anything
 *          the index of its first record (8 bytes)                          follows it
 * records  index (varint), term (varint), then what a COMMIT or a LEASE is   in log order, indexes without a gap
 * SEAL     segment number (8 bytes), record count (varint)                   last; forced before the next segment
 *                                                                           is created
 * </pre>
 *
 * Every segment but the last is therefore sealed and wholly forced: damage in one is corruption. The last may end in
 * a torn tail, which recovery cuts off.
 *
 * <p><b>Replaced records</b> (slice 7 plan N-5). A replica's log may end in records no majority has, and a new leader
 * then has others in their places. Nothing written is changed: a segment that begins at index <i>i</i> replaces every
 * record of the segments before it at <i>i</i> and above. Replacing therefore begins a segment, and what a segment has
 * lost can be told from the headers after it, without reading their records.
 *
 * <p><b>Format 1</b>, before replicas, still reads: no first index in the header, no index or term before a record, and
 * COMMIT the only type. Its records are of term 0 and none is ever replaced. Only format 2 is written.
 */
public final class LogFormat {

    /** The format this build writes. It reads this and those before. */
    public static final int FORMAT_VERSION = 2;

    /** Frame type of a segment's header. */
    public static final int HEADER = 1;

    /** Frame type of a segment's seal. */
    public static final int SEAL = 2;

    /** Frame type of a commit ({@link CommitRecord}). */
    public static final int COMMIT = 16;

    /** Frame type of a leader's lease ({@link LeaseRecord}). Not in format 1. */
    public static final int LEASE = 17;

    static final byte[] MAGIC = {'V', 'X', 'K', 'L'};

    /** The header's payload length: magic, a one-byte varint version, the segment number, its first index. */
    static final int HEADER_PAYLOAD_BYTES = MAGIC.length + 1 + 8 + 8;

    /** The most an index and a term take before a record's own bytes. */
    static final int MAX_PLACE_BYTES = 2 * Varint.MAX_BYTES;

    /** A header frame's length on disk. */
    static final int HEADER_FRAME_BYTES = Frames.size(HEADER_PAYLOAD_BYTES);

    private static final String PREFIX = "log-";
    private static final String SUFFIX = ".wal";
    private static final int DIGITS = 16;

    private LogFormat() {
    }

    /** Whether the log reads records of this type. */
    static boolean isRecordType(int type) {
        return type == COMMIT || type == LEASE;
    }

    /** What a segment's header says: its format, and the index of its first record, 0 in format 1. */
    record Header(int format, long firstIndex) {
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

    static byte[] header(long segment, long firstIndex) {
        ByteWriter out = new ByteWriter(HEADER_PAYLOAD_BYTES);
        out.writeBytes(MAGIC);
        Varint.write(out, FORMAT_VERSION);
        out.writeLong(segment);
        out.writeLong(firstIndex);
        return out.toByteArray();
    }

    /** Reads a header's payload, checking it against the segment it should open. */
    static Header readHeader(byte[] payload, long segment) throws LogCorruptedException {
        try {
            ByteReader in = new ByteReader(payload);
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new LogCorruptedException("segment " + segment + " is not a log segment");
                }
            }
            long version = Varint.read(in);
            if (version < 1 || version > FORMAT_VERSION) {
                throw new LogCorruptedException("segment " + segment + " has log format " + version
                        + "; this build reads 1 to " + FORMAT_VERSION);
            }
            long number = in.readLong();
            long first = version == 1 ? 0 : in.readLong();
            if (number != segment || in.hasRemaining()) {
                throw new LogCorruptedException("segment " + segment + "'s header names segment " + number);
            }
            if (version > 1 && first < 1) {
                throw new LogCorruptedException("segment " + segment + "'s header has first index " + first);
            }
            return new Header((int) version, first);
        } catch (MalformedException e) {
            throw new LogCorruptedException("segment " + segment + "'s header: " + e.getMessage());
        }
    }

    /** A record's payload: its place in the log, then its own bytes. */
    static byte[] record(long index, long term, byte[] payload) {
        ByteWriter out = new ByteWriter(MAX_PLACE_BYTES + payload.length);
        Varint.write(out, index);
        Varint.write(out, term);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    /** The bytes a record of {@code payload} bytes takes on disk. */
    static int recordBytes(long index, long term, int payload) {
        return Frames.size(Varint.size(index) + Varint.size(term) + payload);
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
