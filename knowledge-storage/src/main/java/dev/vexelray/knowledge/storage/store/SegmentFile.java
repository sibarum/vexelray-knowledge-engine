package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.io.ReadFile;
import dev.vexelray.knowledge.api.Timestamp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.CRC32C;

/**
 * A segment: an immutable sorted file of versions (slice 1 plan §7.3), format {@value #FORMAT_VERSION}, named
 * {@code seg-<number>.vxs}.
 *
 * <pre>
 * data blocks   CRC32C frames of type DATA: a count, then versions in order, each
 *                 object (varint), key (varint length, bytes), timestamp (12 bytes),
 *                 value (varint length + 1, 0 for a tombstone; bytes)
 * index         one frame of type INDEX: the newest timestamp in the segment (12 bytes; zero if it is empty), a
 *                 count, then per block its first version's object, key and timestamp, the block's offset and
 *                 length (varints), and its {@link BlockFilter} (varint length, bytes)
 * trailer       40 bytes: magic "VXKS", format (4), segment number (8), index offset (8), index length (4),
 *                 version count (8), CRC32C of the 36 bytes before it (4)
 * </pre>
 *
 * Format 1, which still reads, has neither the newest timestamp nor the filters: such a segment is never skipped, and
 * the first compaction to take it writes format 2.
 *
 * <p>Every byte is under a checksum. The index is read whole when the segment is opened; blocks are read on demand.
 */
final class SegmentFile implements VersionSource {

    static final int FORMAT_VERSION = 2;
    static final int DATA = 1;
    static final int INDEX = 2;
    static final int TRAILER_BYTES = 40;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'S'};
    private static final String PREFIX = "seg-";
    private static final String SUFFIX = ".vxs";
    private static final int DIGITS = 16;

    /** A block's place, the first version in it, and the filter over its keys: {@code null} in format 1. */
    private record Block(Version first, long offset, int length, byte[] filter) {
    }

    private final long number;
    private final ReadFile file;
    private final long size;
    private final long count;
    private final Timestamp newest;
    private final List<Block> blocks;
    private final List<Version> firsts;
    private final LongAdder blocksRead = new LongAdder();

    private SegmentFile(long number, ReadFile file, long size, long count, Timestamp newest,
                        List<Block> blocks) {
        this.number = number;
        this.file = file;
        this.size = size;
        this.count = count;
        this.newest = newest;
        this.blocks = blocks;
        this.firsts = blocks.stream().map(Block::first).toList();
    }

    static String name(long number) {
        String digits = Long.toString(number);
        return PREFIX + "0".repeat(Math.max(0, DIGITS - digits.length())) + digits + SUFFIX;
    }

    /** The segment number in a file name, or -1. */
    static long number(String name) {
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

    long number() {
        return number;
    }

    long size() {
        return size;
    }

    long count() {
        return count;
    }

    /** No version here has a later commit timestamp: {@link Timestamp#MAX} if the segment does not say (format 1). */
    Timestamp newest() {
        return newest;
    }

    // ---- writing ----

    /**
     * Writes {@code versions}, which must be in {@link Version#ORDER} with no two equal, as segment {@code number},
     * and forces it. The caller syncs the directory before naming the segment in a manifest.
     *
     * @return how many versions were written
     */
    static long write(FileIO io, long number, Iterator<Version> versions, int blockBytes) throws IOException {
        return write(io, number, versions, blockBytes, FORMAT_VERSION);
    }

    /** The same in an earlier format, for tests that such a segment still reads. */
    static long write(FileIO io, long number, Iterator<Version> versions, int blockBytes, int format)
            throws IOException {
        List<Block> index = new ArrayList<>();
        ByteWriter block = new ByteWriter(blockBytes + 256);
        ByteWriter frame = new ByteWriter(blockBytes + 256);
        long offset = 0;
        long total = 0;
        int inBlock = 0;
        Version first = null;
        Version previous = null;
        Timestamp newest = Timestamp.ZERO;
        long[] hashes = new long[64];
        int keys = 0;
        try (AppendFile out = io.create(name(number))) {
            while (versions.hasNext() || inBlock > 0) {
                Version v = versions.hasNext() ? versions.next() : null;
                if (v != null && previous != null && Version.ORDER.compare(previous, v) >= 0) {
                    throw new IllegalArgumentException("versions out of order: " + previous + ", " + v);
                }
                if (v != null) {
                    if (inBlock == 0) {
                        first = v;
                    }
                    if (inBlock == 0 || !v.sameKey(previous)) {
                        if (keys == hashes.length) {
                            hashes = Arrays.copyOf(hashes, 2 * keys);
                        }
                        hashes[keys++] = BlockFilter.hash(v.objectId(), v.key());
                    }
                    newest = Timestamp.max(newest, v.ts());
                    writeVersion(block, v);
                    inBlock++;
                    total++;
                    previous = v;
                }
                if (inBlock > 0 && (v == null || block.size() >= blockBytes)) {
                    frame.reset();
                    ByteWriter payload = new ByteWriter(block.size() + 8);
                    Varint.write(payload, inBlock);
                    byte[] body = block.toByteArray();
                    payload.writeBytes(body);
                    Frames.write(frame, DATA, payload.toByteArray());
                    byte[] bytes = frame.toByteArray();
                    out.append(bytes);
                    index.add(new Block(first, offset, bytes.length, BlockFilter.of(hashes, keys)));
                    offset += bytes.length;
                    block.reset();
                    inBlock = 0;
                    keys = 0;
                }
            }
            ByteWriter idx = new ByteWriter();
            if (format > 1) {
                idx.writeBytes(newest.toBytes());
            }
            Varint.write(idx, index.size());
            for (Block b : index) {
                Varint.write(idx, b.first.objectId());
                Varint.write(idx, b.first.key().length);
                idx.writeBytes(b.first.key());
                idx.writeBytes(b.first.ts().toBytes());
                Varint.write(idx, b.offset);
                Varint.write(idx, b.length);
                if (format > 1) {
                    Varint.write(idx, b.filter.length);
                    idx.writeBytes(b.filter);
                }
            }
            frame.reset();
            Frames.write(frame, INDEX, idx.toByteArray());
            byte[] indexBytes = frame.toByteArray();
            out.append(indexBytes);

            ByteWriter trailer = new ByteWriter(TRAILER_BYTES);
            trailer.writeBytes(MAGIC);
            trailer.writeInt(format);
            trailer.writeLong(number);
            trailer.writeLong(offset);
            trailer.writeInt(indexBytes.length);
            trailer.writeLong(total);
            byte[] t = trailer.toByteArray();
            CRC32C crc = new CRC32C();
            crc.update(t);
            trailer.writeInt((int) crc.getValue());
            out.append(trailer.toByteArray());
            out.force();
        }
        return total;
    }

    private static void writeVersion(ByteWriter out, Version v) {
        Varint.write(out, v.objectId());
        Varint.write(out, v.key().length);
        out.writeBytes(v.key());
        out.writeBytes(v.ts().toBytes());
        if (v.value() == null) {
            Varint.write(out, 0);
        } else {
            Varint.write(out, v.value().length + 1L);
            out.writeBytes(v.value());
        }
    }

    // ---- reading ----

    /**
     * The trailer {@code t} of another store's segment, for the same bytes as segment {@code number} of this one: each
     * store numbers its own.
     *
     * @throws StoreCorruptedException if it is not a whole trailer
     */
    static byte[] renumbered(byte[] t, long number) throws StoreCorruptedException {
        CRC32C crc = new CRC32C();
        crc.update(t, 0, TRAILER_BYTES - 4);
        ByteReader in = new ByteReader(t);
        byte[] magic = in.readBytes(MAGIC.length);
        int format = in.readInt();
        in.readLong();
        byte[] rest = in.readBytes(TRAILER_BYTES - 4 - MAGIC.length - 4 - 8);
        if (!java.util.Arrays.equals(magic, MAGIC) || in.readInt() != (int) crc.getValue()) {
            throw new StoreCorruptedException("the trailer of a copied segment is damaged");
        }
        ByteWriter out = new ByteWriter(TRAILER_BYTES);
        out.writeBytes(MAGIC);
        out.writeInt(format);
        out.writeLong(number);
        out.writeBytes(rest);
        crc.reset();
        crc.update(out.toByteArray(), 0, TRAILER_BYTES - 4);
        out.writeInt((int) crc.getValue());
        return out.toByteArray();
    }

    /** Opens segment {@code number}, checking its trailer and index. */
    static SegmentFile open(FileIO io, long number) throws IOException {
        String name = name(number);
        ReadFile file = io.openRead(name);
        try {
            long size = file.size();
            if (size < TRAILER_BYTES) {
                throw new StoreCorruptedException(name + " is too short for a segment");
            }
            byte[] t = new byte[TRAILER_BYTES];
            file.read(size - TRAILER_BYTES, t, 0, TRAILER_BYTES);
            CRC32C crc = new CRC32C();
            crc.update(t, 0, TRAILER_BYTES - 4);
            ByteReader in = new ByteReader(t);
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new StoreCorruptedException(name + " is not a segment");
                }
            }
            int format = in.readInt();
            long n = in.readLong();
            long indexOffset = in.readLong();
            int indexLength = in.readInt();
            long count = in.readLong();
            int expected = in.readInt();
            if ((int) crc.getValue() != expected) {
                throw new StoreCorruptedException(name + "'s trailer fails its checksum");
            }
            if (format < 1 || format > FORMAT_VERSION) {
                throw new StoreCorruptedException(name + " has segment format " + format + "; this build reads 1 to "
                        + FORMAT_VERSION);
            }
            if (n != number || indexOffset < 0 || indexLength < 0
                    || indexOffset + indexLength != size - TRAILER_BYTES) {
                throw new StoreCorruptedException(name + "'s trailer does not match the file");
            }
            byte[] indexFrame = new byte[indexLength];
            file.read(indexOffset, indexFrame, 0, indexLength);
            byte[] payload = frame(indexFrame, INDEX, name + "'s index");
            List<Block> blocks = new ArrayList<>();
            ByteReader idx = new ByteReader(payload);
            Timestamp newest = format == 1 ? Timestamp.MAX : Timestamp.readFrom(idx.readBytes(Timestamp.BYTES), 0);
            int nBlocks = Varint.readLength(idx, payload.length);
            long expectOffset = 0;
            for (int i = 0; i < nBlocks; i++) {
                int object = Varint.readLength(idx, Integer.MAX_VALUE);
                byte[] key = idx.readBytes(Varint.readLength(idx, idx.remaining()));
                Timestamp ts = Timestamp.readFrom(idx.readBytes(Timestamp.BYTES), 0);
                long offset = Varint.read(idx);
                int length = Varint.readLength(idx, Integer.MAX_VALUE);
                byte[] filter = format == 1 ? null : idx.readBytes(Varint.readLength(idx, idx.remaining()));
                if (filter != null && filter.length == 0) {
                    throw new StoreCorruptedException(name + "'s index has an empty filter");
                }
                if (offset != expectOffset) {
                    throw new StoreCorruptedException(name + "'s index skips bytes at " + expectOffset);
                }
                expectOffset += length;
                blocks.add(new Block(Version.seek(object, key, ts), offset, length, filter));
            }
            if (idx.hasRemaining() || expectOffset != indexOffset) {
                throw new StoreCorruptedException(name + "'s index does not cover its blocks");
            }
            return new SegmentFile(number, file, size, count, newest, List.copyOf(blocks));
        } catch (MalformedException | IllegalArgumentException e) {
            file.close();
            throw new StoreCorruptedException(name + ": " + e.getMessage());
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    private static byte[] frame(byte[] bytes, int type, String what) throws StoreCorruptedException {
        Frames.Read r = Frames.read(bytes, 0, bytes.length, Integer.MAX_VALUE - 16);
        if (!(r instanceof Frames.Frame f) || f.type() != type || f.end() != bytes.length) {
            throw new StoreCorruptedException(what + " is damaged: " + r);
        }
        return f.payload();
    }

    /** How many data blocks have been read: what tests of the filters and of skipping count. */
    long blocksRead() {
        return blocksRead.sum();
    }

    private byte[] readPayload(int i, String what) throws IOException {
        Block b = blocks.get(i);
        byte[] bytes = new byte[b.length];
        file.read(b.offset, bytes, 0, b.length);
        blocksRead.increment();
        return frame(bytes, DATA, what);
    }

    private String what(int i) {
        return name(number) + " block " + i;
    }

    /**
     * The newest version of {@code key} at or below {@code at} in this segment, a tombstone included; {@code null} if
     * there is none. Reads only blocks whose filters pass the key.
     */
    Version version(int objectId, byte[] key, Timestamp at) throws IOException {
        Version seek = Version.seek(objectId, key, at);
        long hash = BlockFilter.hash(objectId, key);
        int start = blockOf(seek);
        for (int i = start; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            // Past the block a seek falls in, or in a first one that begins after it, the key is here only if the block
            // begins with it.
            if (Version.ORDER.compare(b.first, seek) > 0 && !b.first.sameKey(seek)) {
                return null;
            }
            if (b.filter != null && !BlockFilter.mayHold(b.filter, hash)) {
                continue;
            }
            Version v = find(i, seek);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** The first version of {@code seek}'s key at or after {@code seek} in block {@code i}, copying no other value. */
    private Version find(int i, Version seek) throws IOException {
        String what = what(i);
        byte[] payload = readPayload(i, what);
        try {
            ByteReader in = new ByteReader(payload);
            for (int n = Varint.readLength(in, payload.length); n > 0; n--) {
                int object = Varint.readLength(in, Integer.MAX_VALUE);
                byte[] key = in.readBytes(Varint.readLength(in, in.remaining()));
                Timestamp ts = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                int v = Varint.readLength(in, in.remaining() + 1);
                int c = Integer.compare(object, seek.objectId());
                c = c != 0 ? c : Arrays.compareUnsigned(key, seek.key());
                if (c > 0) {
                    return null;
                }
                if (c == 0 && ts.compareTo(seek.ts()) <= 0) {
                    return new Version(object, key, ts, v == 0 ? null : in.readBytes(v - 1));
                }
                in.skip(Math.max(0, v - 1));
            }
            return null;
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException(what + ": " + e.getMessage());
        }
    }

    /** The last block whose first version is at or before {@code from}, which cannot be in an earlier one; or 0. */
    private int blockOf(Version from) {
        int at = Collections.binarySearch(firsts, from, Version.ORDER);
        return at >= 0 ? at : Math.max(0, -at - 2);
    }

    private List<Version> readBlock(int i) throws IOException {
        Block b = blocks.get(i);
        String what = what(i);
        byte[] payload = readPayload(i, what);
        try {
            ByteReader in = new ByteReader(payload);
            int n = Varint.readLength(in, payload.length);
            List<Version> out = new ArrayList<>(n);
            for (int k = 0; k < n; k++) {
                int object = Varint.readLength(in, Integer.MAX_VALUE);
                byte[] key = in.readBytes(Varint.readLength(in, in.remaining()));
                Timestamp ts = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                int v = Varint.readLength(in, in.remaining() + 1);
                out.add(new Version(object, key, ts, v == 0 ? null : in.readBytes(v - 1)));
            }
            if (in.hasRemaining()) {
                throw new StoreCorruptedException(what + " has bytes after its versions");
            }
            if (n == 0 || Version.ORDER.compare(out.getFirst(), b.first) != 0) {
                throw new StoreCorruptedException(what + " does not begin where the index says");
            }
            return out;
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException(what + ": " + e.getMessage());
        }
    }

    @Override
    public Iterator<Version> from(Version from) {
        int start = blockOf(from);
        return new Iterator<>() {
            int block = start;
            List<Version> current = List.of();
            int at;
            Version next = advance();

            private Version advance() {
                while (true) {
                    while (at < current.size()) {
                        Version v = current.get(at++);
                        if (Version.ORDER.compare(v, from) >= 0) {
                            return v;
                        }
                    }
                    if (block >= blocks.size()) {
                        return null;
                    }
                    try {
                        current = readBlock(block++);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    at = 0;
                }
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Version next() {
                if (next == null) {
                    throw new NoSuchElementException();
                }
                Version v = next;
                next = advance();
                return v;
            }
        };
    }

    void close() throws IOException {
        file.close();
    }
}
