package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.FileIO;

import java.io.IOException;

/**
 * What a replica must remember of elections (slice 7 plan §6.3): the latest term it has seen, and whom it voted for in
 * it. A replica that forgot could vote twice in one term, and two leaders would follow. So it is {@link #write written}
 * before a vote is sent, whole, as the manifest is.
 *
 * <p>The file {@value #NAME}, format {@value #FORMAT_VERSION}: one CRC32C frame holding the magic {@code "VXKV"}, the
 * format, the term, and the replica voted for (0 for none).
 *
 * @param term the latest term
 * @param to   the replica voted for in it; 0 if none
 */
public record Vote(long term, int to) {

    public static final String NAME = "VOTE";
    static final String TEMP = "VOTE.tmp";
    static final int FORMAT_VERSION = 1;
    private static final byte[] MAGIC = {'V', 'X', 'K', 'V'};
    private static final int TYPE = 1;

    /** A replica that has seen no election. */
    public static final Vote NONE = new Vote(0, 0);

    public Vote {
        if (term < 0 || to < 0 || term == 0 && to != 0) {
            throw new IllegalArgumentException("a vote in term " + term + " for " + to);
        }
    }

    /**
     * Reads the vote, or {@link #NONE} if none was ever written.
     *
     * @throws StoreCorruptedException if it is damaged: it must not be taken for {@link #NONE}
     */
    public static Vote read(FileIO io) throws IOException {
        if (!io.exists(NAME)) {
            return NONE;
        }
        byte[] bytes = io.readAll(NAME);
        Frames.Read r = Frames.read(bytes, 0, bytes.length, bytes.length);
        if (!(r instanceof Frames.Frame f) || f.type() != TYPE || f.end() != bytes.length) {
            throw new StoreCorruptedException("the vote is damaged: " + r);
        }
        try {
            ByteReader in = new ByteReader(f.payload());
            for (byte m : MAGIC) {
                if ((byte) in.readByte() != m) {
                    throw new StoreCorruptedException("the vote is not a vote");
                }
            }
            long format = Varint.read(in);
            if (format != FORMAT_VERSION) {
                throw new StoreCorruptedException("vote format " + format + "; this build reads " + FORMAT_VERSION);
            }
            Vote v = new Vote(Varint.read(in), Varint.readLength(in, Integer.MAX_VALUE));
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after the vote");
            }
            return v;
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("the vote: " + e.getMessage());
        }
    }

    /** Replaces the vote with this one, durably. */
    public void write(FileIO io) throws IOException {
        ByteWriter payload = new ByteWriter();
        payload.writeBytes(MAGIC);
        Varint.write(payload, FORMAT_VERSION);
        Varint.write(payload, term);
        Varint.write(payload, to);
        ByteWriter frame = new ByteWriter();
        Frames.write(frame, TYPE, payload.toByteArray());
        WholeFile.replace(io, NAME, TEMP, frame.toByteArray());
    }
}
