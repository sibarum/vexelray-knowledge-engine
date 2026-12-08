package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.storage.io.FileIO;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the log back after a restart (slice 1 plan §7.3). Read-only: the {@link LogWriter} it hands its result to
 * does the repairs.
 *
 * <p>Segments are read in order. Every one but the last must be whole: a header, valid records, and a seal that
 * counts them. In the last, reading stops at the first record that is cut short or fails its checksum: that is a
 * torn tail, the unforced end of the last write, and is dropped. Anything else is {@link LogCorruptedException}.
 *
 * <p>What this cannot tell apart: a record in the last segment damaged after it was forced looks like a torn tail,
 * and it and everything after it are dropped. Sealed segments have no such blind spot.
 */
public final class LogRecovery {

    private LogRecovery() {
    }

    /** The state the last segment was found in. */
    public enum TailState {
        /** There are no segments: a new log. */
        NONE,
        /** The last segment's header never fully reached the disk; the file holds nothing and is to be replaced. */
        HEADERLESS,
        /** The last segment is open: records up to {@link Tail#end()}, perhaps a torn tail after. */
        OPEN,
        /** The last segment is sealed. */
        SEALED
    }

    /**
     * Where the log ends.
     *
     * @param state   what the last segment looks like
     * @param segment its number; 0 when {@link TailState#NONE}
     * @param end     the offset just past its last valid record (or seal)
     * @param size    the file's size; more than {@code end} when there is a torn tail
     * @param records the records in it
     */
    public record Tail(TailState state, long segment, long end, long size, long records) {
    }

    /**
     * The log as recovered.
     *
     * @param records every record, in log order
     * @param first    the first segment read; 0 when there are none
     * @param tail     where it ends
     * @param obsolete segments below the cutoff, skipped unread: the caller may delete them
     */
    public record Recovered(List<LogRecord> records, long first, Tail tail, List<Long> obsolete) {

        /** The commit records, decoded, in log order. */
        public List<CommitRecord> commits() {
            return records.stream().filter(r -> r.type() == LogFormat.COMMIT).map(LogRecord::commit).toList();
        }
    }

    /**
     * Reads every segment in {@code io}.
     *
     * @throws LogCorruptedException if the log is damaged beyond a torn tail
     */
    public static Recovered recover(FileIO io, LogConfig config) throws IOException {
        return recover(io, config, 0);
    }

    /**
     * Reads the segments numbered {@code from} and up. Those below are skipped unread and listed as obsolete: the
     * version store passes the first segment its manifest needs (the one holding the last flushed commit, or an earlier
     * one an index file's catch-up starts in), so segments wholly flushed are never read again, and a
     * crash that kept only some of their deletions leaves no gap that looks like damage.
     *
     * @throws LogCorruptedException if the log is damaged beyond a torn tail, or segment {@code from} is missing
     */
    public static Recovered recover(FileIO io, LogConfig config, long from) throws IOException {
        List<Long> segments = new ArrayList<>();
        List<Long> obsolete = new ArrayList<>();
        for (String name : io.list()) {
            long n = LogFormat.segmentNumber(name);
            if (n > 0 && n < from) {
                obsolete.add(n);
            } else if (n > 0) {
                segments.add(n);
            }
        }
        if (from > 0 && (segments.isEmpty() || segments.getFirst() != from)) {
            throw new LogCorruptedException("segment " + from + ", the first the manifest needs (its last flushed "
                    + "commit or an index file's catch-up), is missing");
        }
        if (segments.isEmpty()) {
            return new Recovered(List.of(), 0, new Tail(TailState.NONE, 0, 0, 0, 0), List.of());
        }
        for (int i = 1; i < segments.size(); i++) {
            if (segments.get(i) != segments.get(i - 1) + 1) {
                throw new LogCorruptedException("segment " + (segments.get(i - 1) + 1) + " is missing");
            }
        }
        List<LogRecord> records = new ArrayList<>();
        Tail tail = null;
        for (int i = 0; i < segments.size(); i++) {
            long n = segments.get(i);
            boolean last = i == segments.size() - 1;
            tail = readSegment(io.readAll(LogFormat.segmentName(n)), n, last, config, records);
        }
        return new Recovered(List.copyOf(records), segments.getFirst(), tail, List.copyOf(obsolete));
    }

    /**
     * Reads one segment's records again, for a reader of the log kept for changefeeds (slice 5 plan §6.5). A sealed
     * segment must be whole. The segment being written ({@code open}) is read up to the first record not yet whole on
     * disk: a record appended after the caller's last force may be half there, and is left out with what follows.
     *
     * @throws java.io.FileNotFoundException if the segment has been deleted
     * @throws LogCorruptedException if a sealed segment is damaged
     */
    public static List<LogRecord> read(FileIO io, LogConfig config, long segment, boolean open) throws IOException {
        List<LogRecord> records = new ArrayList<>();
        readSegment(io.readAll(LogFormat.segmentName(segment)), segment, open, config, records);
        return records;
    }

    private static Tail readSegment(byte[] bytes, long segment, boolean last, LogConfig config,
                                    List<LogRecord> into) throws LogCorruptedException {
        Frames.Read header = Frames.read(bytes, 0, bytes.length, config.maxRecordBytes());
        if (!(header instanceof Frames.Frame h) || h.type() != LogFormat.HEADER) {
            // The header is forced before anything is written behind it: only a file no longer than a header can
            // have lost it to a crash.
            if (last && bytes.length <= LogFormat.HEADER_FRAME_BYTES) {
                return new Tail(TailState.HEADERLESS, segment, 0, bytes.length, 0);
            }
            throw new LogCorruptedException("segment " + segment + " has no valid header: " + describe(header));
        }
        LogFormat.checkHeader(h.payload(), segment);
        int at = h.end();
        long count = 0;
        while (true) {
            Frames.Read read = Frames.read(bytes, at, bytes.length, config.maxRecordBytes());
            if (read instanceof Frames.Frame f) {
                if (f.type() == LogFormat.SEAL) {
                    LogFormat.checkSeal(f.payload(), segment, count);
                    if (f.end() != bytes.length) {
                        throw new LogCorruptedException("segment " + segment + " has bytes after its seal");
                    }
                    return new Tail(TailState.SEALED, segment, f.end(), bytes.length, count);
                }
                if (!LogFormat.isRecordType(f.type())) {
                    throw new LogCorruptedException("segment " + segment + " holds a record of unknown type "
                            + f.type() + " at " + at + ", perhaps from a newer build");
                }
                LogRecord r = new LogRecord(new LogPosition(segment, at), f.type(), f.payload());
                if (f.type() == LogFormat.COMMIT) {
                    try {
                        CommitRecord.decode(f.payload());
                    } catch (MalformedException e) {
                        throw new LogCorruptedException("segment " + segment + " at " + at + ": " + e.getMessage());
                    }
                }
                into.add(r);
                count++;
                at = f.end();
            } else if (last) {
                return new Tail(TailState.OPEN, segment, at, bytes.length, count);   // end, or a torn tail
            } else {
                throw new LogCorruptedException("segment " + segment + " at " + at + ": " + describe(read)
                        + ", but later segments follow it");
            }
        }
    }

    private static String describe(Frames.Read read) {
        return switch (read) {
            case Frames.Frame f -> "a frame of type " + f.type();
            case Frames.Truncated t -> "the file ends";
            case Frames.Corrupt c -> c.why();
        };
    }
}
