package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.vector.XxHash64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A vector index file (slice 4 plan §7.5), format {@value #FORMAT}: a sequence of CRC32C frames.
 *
 * <ol>
 *   <li>A <b>header</b>: the magic {@code "VXKV"}, the format, the vector table's name, the build and the watermark
 *       timestamps, and for each graph its declaration (kind, metric, parameters sorted), the randomness it has drawn,
 *       and its length.</li>
 *   <li><b>Blocks</b> of at most {@value #BLOCK} bytes, each checksummed, holding the graphs one after another, each
 *       in its plugin's own versioned format.</li>
 *   <li>A <b>trailer</b>: the block count, the total length, and XXH64 of the whole of it, so a file cut at a block
 *       boundary, or with blocks swapped, is not taken for whole.</li>
 * </ol>
 *
 * Anything else, after the trailer included, is damage: the file is not read, and the index is rebuilt.
 */
final class IndexFileFormat {

    static final int FORMAT = 1;
    static final int BLOCK = 64 << 10;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'V'};
    private static final int HEADER = 1;
    private static final int DATA = 2;
    private static final int TRAILER = 3;

    private IndexFileFormat() {
    }

    /** One graph: its declaration, the draws its randomness has made, and its bytes in its plugin's format. */
    record Graph(EmbeddingDef.VectorIndex index, long draws, byte[] payload) {
    }

    /** A whole file. */
    record Read(String table, Timestamp builtAt, Timestamp watermark, List<Graph> graphs) {
    }

    static byte[] write(Read file) {
        ByteWriter h = new ByteWriter();
        h.writeBytes(MAGIC);
        Varint.write(h, FORMAT);
        text(h, file.table());
        h.writeBytes(file.builtAt().toBytes());
        h.writeBytes(file.watermark().toBytes());
        Varint.write(h, file.graphs().size());
        ByteWriter all = new ByteWriter();
        for (Graph g : file.graphs()) {
            text(h, g.index().kind());
            text(h, g.index().metric().name());
            Varint.write(h, g.index().params().size());
            for (Map.Entry<String, String> p : new TreeMap<>(g.index().params()).entrySet()) {
                text(h, p.getKey());
                text(h, p.getValue());
            }
            Varint.write(h, g.draws());
            Varint.write(h, g.payload().length);
            all.writeBytes(g.payload());
        }
        byte[] payload = all.toByteArray();
        ByteWriter out = new ByteWriter(payload.length + payload.length / 1000 + 256);
        Frames.write(out, HEADER, h.toByteArray());
        int blocks = 0;
        for (int at = 0; at < payload.length; at += BLOCK) {
            Frames.write(out, DATA, Arrays.copyOfRange(payload, at, Math.min(payload.length, at + BLOCK)));
            blocks++;
        }
        ByteWriter t = new ByteWriter();
        Varint.write(t, blocks);
        Varint.write(t, payload.length);
        t.writeLong(XxHash64.hash(payload));
        Frames.write(out, TRAILER, t.toByteArray());
        return out.toByteArray();
    }

    /**
     * Reads a file {@link #write} wrote.
     *
     * @throws IOException if it is damaged, cut short, or of another format
     */
    static Read read(byte[] bytes) throws IOException {
        try {
            Frames.Frame header = frame(bytes, 0, HEADER);
            ByteReader in = new ByteReader(header.payload());
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new IOException("not a vector index file");
                }
            }
            long format = Varint.read(in);
            if (format != FORMAT) {
                throw new IOException("vector index file format " + format + "; this build reads " + FORMAT);
            }
            String table = text(in);
            Timestamp builtAt = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
            Timestamp watermark = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
            int n = Varint.readLength(in, in.remaining());
            List<EmbeddingDef.VectorIndex> defs = new ArrayList<>();
            long[] draws = new long[n];
            int[] lengths = new int[n];
            long total = 0;
            for (int i = 0; i < n; i++) {
                String kind = text(in);
                ScoreMode metric = ScoreMode.valueOf(text(in));
                int p = Varint.readLength(in, in.remaining());
                Map<String, String> params = new TreeMap<>();
                for (int j = 0; j < p; j++) {
                    params.put(text(in), text(in));
                }
                defs.add(new EmbeddingDef.VectorIndex(kind, metric, params));
                draws[i] = Varint.read(in);
                lengths[i] = Varint.readLength(in, Integer.MAX_VALUE);
                total += lengths[i];
            }
            if (in.hasRemaining()) {
                throw new IOException("bytes after the vector index file's header");
            }
            if (total > bytes.length) {
                throw new IOException("a vector index file of " + bytes.length + " bytes claims " + total);
            }
            ByteWriter all = new ByteWriter((int) total);
            int at = header.end();
            int blocks = 0;
            Frames.Frame f;
            while ((f = frame(bytes, at, -1)).type() == DATA) {
                all.writeBytes(f.payload());
                blocks++;
                at = f.end();
            }
            if (f.type() != TRAILER) {
                throw new IOException("a frame of type " + f.type() + " in a vector index file");
            }
            if (f.end() != bytes.length) {
                throw new IOException("bytes after the vector index file's trailer");
            }
            ByteReader t = new ByteReader(f.payload());
            long wantBlocks = Varint.read(t);
            long wantLength = Varint.read(t);
            long hash = t.readLong();
            byte[] payload = all.toByteArray();
            if (t.hasRemaining() || wantBlocks != blocks || wantLength != payload.length || wantLength != total
                    || hash != XxHash64.hash(payload)) {
                throw new IOException("a vector index file whose trailer does not match its blocks");
            }
            List<Graph> graphs = new ArrayList<>(n);
            int from = 0;
            for (int i = 0; i < n; i++) {
                graphs.add(new Graph(defs.get(i), draws[i], Arrays.copyOfRange(payload, from, from + lengths[i])));
                from += lengths[i];
            }
            return new Read(table, builtAt, watermark, graphs);
        } catch (MalformedException | IllegalArgumentException | IndexOutOfBoundsException e) {
            throw new IOException("a damaged vector index file: " + e.getMessage(), e);
        }
    }

    /** The frame at {@code at}, of type {@code type} unless that is -1. */
    private static Frames.Frame frame(byte[] bytes, int at, int type) throws IOException {
        Frames.Read r = Frames.read(bytes, at, bytes.length, bytes.length);
        if (!(r instanceof Frames.Frame f)) {
            throw new IOException("a vector index file at " + at + ": " + r);
        }
        if (type >= 0 && f.type() != type) {
            throw new IOException("a vector index file at " + at + ": a frame of type " + f.type());
        }
        return f;
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }
}
