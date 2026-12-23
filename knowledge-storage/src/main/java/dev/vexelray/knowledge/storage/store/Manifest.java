package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;

import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.LogPosition;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The version store's manifest (slice 1 plan §7.3): which segments are live, newest data first, and how much of the
 * log they cover; and, since format 2 (slice 4 plan §7.5), which index files are live and where in the log each one's
 * catch-up starts; and, since format 3 (slice 7 plan §6.3), what the log below the coverage would have said, and which
 * replicas this is one of. Format {@value #FORMAT_VERSION}: one CRC32C frame holding the magic {@code "VXKM"}, the
 * format, a generation that rises with every replacement, the coverage (if any) as position, index, term and lease, the
 * segment numbers, the index files as key, file number and held log position, and the replicas (if formed). Format 1,
 * without index files, and format 2, whose coverage is a position alone, still read.
 *
 * <p>Replaced whole: written to {@value #TEMP}, forced, renamed over {@value #NAME}, and the directory synced. A crash
 * leaves the old manifest or the new one.
 *
 * @param generation how many times it has been replaced
 * @param covered    the log through the last record whose writes are all in the segments; {@code null} if none
 * @param segments   the live segments' numbers, newest data first
 * @param indexFiles the live index files, one per key
 * @param replicas   the replicas this is one of; {@code null} if never formed: a cluster of one
 */
record Manifest(long generation, Covered covered, List<Long> segments, List<IndexFile> indexFiles,
                Replicas replicas) {

    static final String NAME = "MANIFEST";
    static final String TEMP = "MANIFEST.tmp";
    static final int FORMAT_VERSION = 3;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'M'};
    private static final int TYPE = 1;

    static final Manifest EMPTY = new Manifest(0, null, List.of(), List.of(), null);

    Manifest {
        segments = List.copyOf(segments);
        indexFiles = List.copyOf(indexFiles);
    }

    /** The next manifest, with these segments and coverage, and the same index files. */
    Manifest next(Covered covered, List<Long> segments) {
        return new Manifest(generation + 1, covered, segments, indexFiles, replicas);
    }

    /** This manifest with its coverage said in full: for one read in a format that gave a position alone. */
    Manifest covering(Covered covered) {
        return new Manifest(generation, covered, segments, indexFiles, replicas);
    }

    /** The next manifest, of another replica's store put in place of this one's. It has no index files yet. */
    Manifest copied(Covered covered, List<Long> segments) {
        return new Manifest(generation + 1, covered, segments, List.of(), replicas);
    }

    /** The next manifest, of a store that is one of {@code replicas}. */
    Manifest withReplicas(Replicas replicas) {
        return new Manifest(generation + 1, covered, segments, indexFiles, replicas);
    }

    /** The next manifest, with {@code key}'s index file replaced by {@code file}, or removed if that is null. */
    Manifest withIndexFile(String key, IndexFile file) {
        List<IndexFile> files = new ArrayList<>();
        for (IndexFile f : indexFiles) {
            if (!f.key().equals(key)) {
                files.add(f);
            }
        }
        if (file != null) {
            files.add(file);
        }
        return new Manifest(generation + 1, covered, segments, files, replicas);
    }

    /** {@code key}'s index file, or null. */
    IndexFile indexFile(String key) {
        for (IndexFile f : indexFiles) {
            if (f.key().equals(key)) {
                return f;
            }
        }
        return null;
    }

    /**
     * The first log segment still needed: the one holding the last flushed commit, or an earlier one where an index
     * file's catch-up starts; 0 if the whole log is.
     */
    long logFrom() {
        long from = covered == null ? 0 : covered.position().segment();
        for (IndexFile f : indexFiles) {
            from = Math.min(from, f.hold().segment());
        }
        return from;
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
            if (format < 1 || format > FORMAT_VERSION) {
                throw new StoreCorruptedException("manifest format " + format + "; this build reads 1 to "
                        + FORMAT_VERSION);
            }
            long generation = Varint.read(in);
            Covered covered = null;
            if (in.readByte() == 1) {
                LogPosition at = new LogPosition(Varint.read(in), Varint.read(in));
                covered = format < 3 ? new Covered(at, 0, 0, Timestamp.ZERO)
                        : new Covered(at, Varint.read(in), Varint.read(in),
                                Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0));
            }
            int n = Varint.readLength(in, in.remaining());
            List<Long> segments = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                segments.add(Varint.read(in));
            }
            List<IndexFile> files = new ArrayList<>();
            if (format >= 2) {
                int k = Varint.readLength(in, in.remaining());
                for (int i = 0; i < k; i++) {
                    String key = new String(in.readBytes(Varint.readLength(in, in.remaining())),
                            StandardCharsets.UTF_8);
                    long number = Varint.read(in);
                    files.add(new IndexFile(key, number, new LogPosition(Varint.read(in), Varint.read(in))));
                }
            }
            Replicas replicas = format >= 3 && in.readByte() == 1 ? Replicas.decode(in) : null;
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after the manifest");
            }
            return new Manifest(generation, covered, segments, files, replicas);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("the manifest: " + e.getMessage());
        }
    }

    /** Replaces the manifest with this one, durably. */
    void write(FileIO io) throws IOException {
        write(io, FORMAT_VERSION);
    }

    /** Replaces the manifest with this one in format {@code format}; an older one only to test that those still read. */
    void write(FileIO io, int format) throws IOException {
        if (format == 1 && !indexFiles.isEmpty() || format < 3 && replicas != null) {
            throw new IllegalArgumentException("format " + format + " cannot say all of this");
        }
        ByteWriter payload = new ByteWriter();
        payload.writeBytes(MAGIC);
        Varint.write(payload, format);
        Varint.write(payload, generation);
        if (covered == null) {
            payload.writeByte(0);
        } else {
            payload.writeByte(1);
            Varint.write(payload, covered.position().segment());
            Varint.write(payload, covered.position().offset());
            if (format >= 3) {
                Varint.write(payload, covered.index());
                Varint.write(payload, covered.term());
                payload.writeBytes(covered.lease().toBytes());
            }
        }
        Varint.write(payload, segments.size());
        for (long s : segments) {
            Varint.write(payload, s);
        }
        if (format >= 2) {
            Varint.write(payload, indexFiles.size());
            for (IndexFile f : indexFiles) {
                byte[] key = f.key().getBytes(StandardCharsets.UTF_8);
                Varint.write(payload, key.length);
                payload.writeBytes(key);
                Varint.write(payload, f.number());
                Varint.write(payload, f.hold().segment());
                Varint.write(payload, f.hold().offset());
            }
        }
        if (format >= 3) {
            payload.writeByte(replicas == null ? 0 : 1);
            if (replicas != null) {
                replicas.encode(payload);
            }
        }
        ByteWriter frame = new ByteWriter();
        Frames.write(frame, TYPE, payload.toByteArray());
        WholeFile.replace(io, NAME, TEMP, frame.toByteArray());
    }
}
