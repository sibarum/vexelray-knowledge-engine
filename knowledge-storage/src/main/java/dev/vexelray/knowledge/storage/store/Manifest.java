package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.LogPosition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The version store's manifest (slice 1 plan §7.3): which segments are live, newest data first, and how much of the
 * log they cover. Format {@value #FORMAT_VERSION}: one CRC32C frame holding the magic {@code "VXKM"}, the format, a
 * generation that rises with every replacement, the covered log position (if any) and the segment numbers.
 *
 * <p>Replaced whole: written to {@value #TEMP}, forced, renamed over {@value #NAME}, and the directory synced. A crash
 * leaves the old manifest or the new one.
 *
 * @param generation how many times it has been replaced
 * @param covered    the log position of the last commit whose writes are all in the segments; {@code null} if none
 * @param segments   the live segments' numbers, newest data first
 */
record Manifest(long generation, LogPosition covered, List<Long> segments) {

    static final String NAME = "MANIFEST";
    static final String TEMP = "MANIFEST.tmp";
    static final int FORMAT_VERSION = 1;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'M'};
    private static final int TYPE = 1;

    static final Manifest EMPTY = new Manifest(0, null, List.of());

    Manifest {
        segments = List.copyOf(segments);
    }

    /** The next manifest, with these segments and coverage. */
    Manifest next(LogPosition covered, List<Long> segments) {
        return new Manifest(generation + 1, covered, segments);
    }

    /** Reads the manifest, or {@link #EMPTY} if there is none. */
    static Manifest read(FileIO io) throws IOException {
        if (!io.exists(NAME)) {
            return EMPTY;
        }
        byte[] bytes = io.readAll(NAME);
        Frames.Read r = Frames.read(bytes, 0, bytes.length, bytes.length);
        if (!(r instanceof Frames.Frame f) || f.type() != TYPE || f.end() != bytes.length) {
            throw new StoreCorruptedException("the manifest is damaged: " + r);
        }
        try {
            ByteReader in = new ByteReader(f.payload());
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new StoreCorruptedException("the manifest is not a manifest");
                }
            }
            long format = Varint.read(in);
            if (format != FORMAT_VERSION) {
                throw new StoreCorruptedException("manifest format " + format + "; this build reads " + FORMAT_VERSION);
            }
            long generation = Varint.read(in);
            LogPosition covered = null;
            if (in.readByte() == 1) {
                covered = new LogPosition(Varint.read(in), Varint.read(in));
            }
            int n = Varint.readLength(in, in.remaining());
            List<Long> segments = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                segments.add(Varint.read(in));
            }
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after the manifest");
            }
            return new Manifest(generation, covered, segments);
        } catch (MalformedException e) {
            throw new StoreCorruptedException("the manifest: " + e.getMessage());
        }
    }

    /** Replaces the manifest with this one, durably. */
    void write(FileIO io) throws IOException {
        ByteWriter payload = new ByteWriter();
        payload.writeBytes(MAGIC);
        Varint.write(payload, FORMAT_VERSION);
        Varint.write(payload, generation);
        if (covered == null) {
            payload.writeByte(0);
        } else {
            payload.writeByte(1);
            Varint.write(payload, covered.segment());
            Varint.write(payload, covered.offset());
        }
        Varint.write(payload, segments.size());
        for (long s : segments) {
            Varint.write(payload, s);
        }
        ByteWriter frame = new ByteWriter();
        Frames.write(frame, TYPE, payload.toByteArray());
        io.delete(TEMP);
        try (AppendFile f = io.create(TEMP)) {
            f.append(frame.toByteArray());
            f.force();
        }
        io.rename(TEMP, NAME);
        io.syncDirectory();
    }
}
