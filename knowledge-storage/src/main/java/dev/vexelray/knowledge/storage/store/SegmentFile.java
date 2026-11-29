package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.io.ReadFile;
import dev.vexelray.knowledge.time.Timestamp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.zip.CRC32C;

/**
 * A segment: an immutable sorted file of versions (slice 1 plan §7.3), format {@value #FORMAT_VERSION}, named
 * {@code seg-<number>.vxs}.
 *
 * <pre>
 * data blocks   CRC32C frames of type DATA: a count, then versions in order, each
 *                 object (varint), key (varint length, bytes), timestamp (12 bytes),
 *                 value (varint length + 1, 0 for a tombstone; bytes)
 * index         one frame of type INDEX: a count, then per block its first version's object, key and timestamp,
 *                 and the block's offset and length (varints)
 * trailer       40 bytes: magic "VXKS", format (4), segment number (8), index offset (8), index length (4),
 *                 version count (8), CRC32C of the 36 bytes before it (4)
 * </pre>
 *
 * Every byte is under a checksum. The index is read whole when the segment is opened; blocks are read on demand.
 */
final class SegmentFile implements VersionSource {

    static final int FORMAT_VERSION = 1;
    static final int DATA = 1;
    static final int INDEX = 2;
    static final int TRAILER_BYTES = 40;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'S'};
    private static final String PREFIX = "seg-";
    private static final String SUFFIX = ".vxs";
    private static final int DIGITS = 16;

    /** A block's place, and the first version in it. */
    private record Block(Version first, long offset, int length) {
    }

    private final long number;
    private final ReadFile file;
    private final long size;
    private final long count;
    private final List<Block> blocks;
    private final List<Version> firsts;

    private SegmentFile(long number, ReadFile file, long size, long count, List<Block> blocks) {
        this.number = number;
        this.file = file;
        this.size = size;
        this.count = count;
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

    // ---- writing ----

    /**
     * Writes {@code versions}, which must be in {@link Version#ORDER} with no two equal, as segment {@code number},
     * and forces it. The caller syncs the directory before naming the segment in a manifest.
     *
     * @return how many versions were written
     */
    static long write(FileIO io, long number, Iterator<Version> versions, int blockBytes) throws IOException {
        List<Block> index = new ArrayList<>();
        ByteWriter block = new ByteWriter(blockBytes + 256);
        ByteWriter frame = new ByteWriter(blockBytes + 256);
        long offset = 0;
        long total = 0;
        int inBlock = 0;
        Version first = null;
        Version previous = null;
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
                    index.add(new Block(first, offset, bytes.length));
                    offset += bytes.length;
                    block.reset();
                    inBlock = 0;
                }
            }
            ByteWriter idx = new ByteWriter();
            Varint.write(idx, index.size());
            for (Block b : index) {
                Varint.write(idx, b.first.objectId());
                Varint.write(idx, b.first.key().length);
                idx.writeBytes(b.first.key());
                idx.writeBytes(b.first.ts().toBytes());
                Varint.write(idx, b.offset);
                Varint.write(idx, b.length);
            }
            frame.reset();
            Frames.write(frame, INDEX, idx.toByteArray());
            byte[] indexBytes = frame.toByteArray();
            out.append(indexBytes);

            ByteWriter trailer = new ByteWriter(TRAILER_BYTES);
            trailer.writeBytes(MAGIC);
            trailer.writeInt(FORMAT_VERSION);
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
            if (format != FORMAT_VERSION) {
                throw new StoreCorruptedException(name + " has segment format " + format + "; this build reads "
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
            int nBlocks = Varint.readLength(idx, payload.length);
            long expectOffset = 0;
            for (int i = 0; i < nBlocks; i++) {
                int object = Varint.readLength(idx, Integer.MAX_VALUE);
                byte[] key = idx.readBytes(Varint.readLength(idx, idx.remaining()));
                Timestamp ts = Timestamp.readFrom(idx.readBytes(Timestamp.BYTES), 0);
                long offset = Varint.read(idx);
                int length = Varint.readLength(idx, Integer.MAX_VALUE);
                if (offset != expectOffset) {
                    throw new StoreCorruptedException(name + "'s index skips bytes at " + expectOffset);
                }
                expectOffset += length;
                blocks.add(new Block(Version.seek(object, key, ts), offset, length));
            }
            if (idx.hasRemaining() || expectOffset != indexOffset) {
                throw new StoreCorruptedException(name + "'s index does not cover its blocks");
            }
            return new SegmentFile(number, file, size, count, List.copyOf(blocks));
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

    private List<Version> readBlock(int i) throws IOException {
        Block b = blocks.get(i);
        byte[] bytes = new byte[b.length];
        file.read(b.offset, bytes, 0, b.length);
        String what = name(number) + " block " + i;
        byte[] payload = frame(bytes, DATA, what);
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
        // The last block whose first version is at or before `from`; `from` cannot be in an earlier one.
        int lo = Collections.binarySearch(firsts, from, Version.ORDER);
        int start = lo >= 0 ? lo : Math.max(0, -lo - 2);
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
