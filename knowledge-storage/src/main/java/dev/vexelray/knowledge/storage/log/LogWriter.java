package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;

import java.io.Closeable;
import java.io.IOException;

/**
 * Appends to the log. The shard's single writer (the sequencer) uses it: append a batch of records, then
 * {@link #force()} once, which is group commit. A record is durable only once a {@code force} after it returns.
 *
 * <p>Opening repairs what {@link LogRecovery} found: a torn tail is cut off and the last segment sealed, or a
 * headerless last segment removed, and a fresh segment is begun. So a writer only ever appends to a segment it
 * created, and every segment before it is sealed.
 *
 * <p>After any {@link IOException} the writer is failed and refuses everything: what reached the disk is unknown, and
 * the shard must restart and recover. Not thread-safe.
 */
public final class LogWriter implements Closeable {

    private final FileIO io;
    private final LogConfig config;
    private final ByteWriter frame = new ByteWriter();
    private AppendFile file;
    private long segment;
    private long offset;
    private long records;
    private boolean failed;

    private LogWriter(FileIO io, LogConfig config) {
        this.io = io;
        this.config = config;
    }

    /** Repairs the tail {@code recovered} found and opens a new segment after it. */
    public static LogWriter open(FileIO io, LogConfig config, LogRecovery.Recovered recovered) throws IOException {
        LogWriter w = new LogWriter(io, config);
        LogRecovery.Tail tail = recovered.tail();
        long next = switch (tail.state()) {
            case NONE -> 1;
            case SEALED -> tail.segment() + 1;
            case HEADERLESS -> {
                io.delete(LogFormat.segmentName(tail.segment()));
                io.syncDirectory();
                yield tail.segment();
            }
            case OPEN -> {
                String name = LogFormat.segmentName(tail.segment());
                if (tail.size() > tail.end()) {
                    io.truncate(name, tail.end());
                }
                try (AppendFile f = io.openAppend(name)) {
                    w.frame.reset();
                    Frames.write(w.frame, LogFormat.SEAL, LogFormat.seal(tail.segment(), tail.records()));
                    f.append(w.frame.toByteArray());
                    f.force();
                }
                yield tail.segment() + 1;
            }
        };
        w.begin(next);
        return w;
    }

    /** Appends a commit. Not durable until {@link #force()}. */
    public LogPosition appendCommit(CommitRecord commit) throws IOException {
        return append(LogFormat.COMMIT, commit.encode());
    }

    /**
     * Appends a record. Not durable until {@link #force()}. If it would take the segment past its size, the segment is
     * sealed (which forces it) and the record begins the next.
     */
    public LogPosition append(int type, byte[] payload) throws IOException {
        alive();
        if (!LogFormat.isRecordType(type)) {
            throw new IllegalArgumentException("not a record type: " + type);
        }
        if (payload.length > config.maxRecordBytes()) {
            throw new IllegalArgumentException("record of " + payload.length + " bytes, over " + config.maxRecordBytes());
        }
        try {
            if (records > 0 && offset + Frames.size(payload.length) > config.segmentBytes()) {
                seal();
                begin(segment + 1);
            }
            LogPosition at = new LogPosition(segment, offset);
            write(type, payload);
            records++;
            return at;
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** Makes every record appended so far durable. */
    public void force() throws IOException {
        alive();
        try {
            file.force();
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** Where the next record will start. */
    public LogPosition end() {
        return new LogPosition(segment, offset);
    }

    /** The segment being written. */
    public long segment() {
        return segment;
    }

    /** Closes the segment without sealing it; the next open seals it. Appended records not forced may be lost. */
    @Override
    public void close() throws IOException {
        failed = true;
        if (file != null) {
            file.close();
        }
    }

    private void begin(long number) throws IOException {
        file = io.create(LogFormat.segmentName(number));
        segment = number;
        offset = 0;
        records = 0;
        write(LogFormat.HEADER, LogFormat.header(number));
        file.force();                 // the header is on disk before any record is written behind it
        io.syncDirectory();           // and the segment's name before any record in it is acknowledged
    }

    private void seal() throws IOException {
        write(LogFormat.SEAL, LogFormat.seal(segment, records));
        file.force();
        file.close();
    }

    private void write(int type, byte[] payload) throws IOException {
        frame.reset();
        Frames.write(frame, type, payload);
        byte[] bytes = frame.toByteArray();
        file.append(bytes);
        offset += bytes.length;
    }

    private void alive() throws IOException {
        if (failed) {
            throw new IOException("the log writer has failed or is closed; recover the log");
        }
    }
}
