package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.io.ReadFile;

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
 * <p><b>What is answered</b> is the log as it stands: a record a later segment replaced ({@link LogFormat}) is left out.
 * The rest have indexes without a gap and terms that never fall. Which of them are known to be committed is not the
 * log's to say. A format 1 segment does not number its records: they are numbered back from the first segment that does,
 * or from 1 if none does yet.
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
     * @param segment its number; when {@link TailState#NONE}, the one before the first to be made: 0, but for a log
     *                that begins anew
     * @param end     the offset just past its last valid record (or seal)
     * @param size    the file's size; more than {@code end} when there is a torn tail
     * @param records the records in it
     */
    public record Tail(TailState state, long segment, long end, long size, long records) {
    }

    /**
     * The log as recovered.
     *
     * @param records   every record that was not replaced, in log order
     * @param first     the first segment read; 0 when there are none
     * @param tail      where it ends
     * @param obsolete  segments below the cutoff, skipped unread: the caller may delete them
     * @param nextIndex the index the next record takes
     */
    public record Recovered(List<LogRecord> records, long first, Tail tail, List<Long> obsolete, long nextIndex) {

        /** The last record's term; 0 if there is none. */
        public long lastTerm() {
            return records.isEmpty() ? 0 : records.getLast().term();
        }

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
        return recover(io, config, from, 0);
    }

    /**
     * The same, for a log that may begin anew at segment {@code from}, after a copy of a store was put in place (slice 7
     * plan N-8): a crash may have come before that segment was made.
     *
     * @param begins the index the first record of segment {@code from} takes, if the log begins anew there; else 0
     */
    public static Recovered recover(FileIO io, LogConfig config, long from, long begins) throws IOException {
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
        if (from > 0 && begins > 0 && segments.isEmpty()) {
            return new Recovered(List.of(), 0, new Tail(TailState.NONE, from - 1, 0, 0, 0), List.copyOf(obsolete),
                    begins);
        }
        if (from > 0 && (segments.isEmpty() || segments.getFirst() != from)) {
            throw new LogCorruptedException("segment " + from + ", the first the manifest needs (its last flushed "
                    + "commit or an index file's catch-up), is missing");
        }
        if (segments.isEmpty()) {
            return new Recovered(List.of(), 0, new Tail(TailState.NONE, 0, 0, 0, 0), List.of(), 1);
        }
        for (int i = 1; i < segments.size(); i++) {
            if (segments.get(i) != segments.get(i - 1) + 1) {
                throw new LogCorruptedException("segment " + (segments.get(i - 1) + 1) + " is missing");
            }
        }
        List<LogRecord> records = new ArrayList<>();
        Tail tail = null;
        long next = 0;                          // 0 until a segment that numbers its records has been read
        for (int i = 0; i < segments.size(); i++) {
            long n = segments.get(i);
            boolean last = i == segments.size() - 1;
            List<LogRecord> own = new ArrayList<>();
            Segment s = readSegment(io.readAll(LogFormat.segmentName(n)), n, last, config, own);
            tail = s.tail();
            if (s.header() == null) {
                continue;                       // headerless: it says nothing, and is the last
            }
            long first = s.header().firstIndex();
            if (first == 0) {
                if (next != 0) {
                    throw new LogCorruptedException("segment " + n + " has log format 1, but one before it does not");
                }
            } else if (next == 0) {
                number(records, first - records.size());
            } else if (first > next) {
                throw new LogCorruptedException("segment " + n + " begins at index " + first + ", but the log before it "
                        + "ends at " + (next - 1));
            } else {
                while (!records.isEmpty() && records.getLast().index() >= first) {
                    records.removeLast();       // replaced
                }
            }
            if (!own.isEmpty() && !records.isEmpty() && own.getFirst().term() < records.getLast().term()) {
                throw new LogCorruptedException("segment " + n + " begins in term " + own.getFirst().term()
                        + ", after term " + records.getLast().term());
            }
            records.addAll(own);
            next = first == 0 ? 0 : first + own.size();
        }
        if (next == 0 && begins > 0) {
            next = begins;                      // its first segment has no header yet
        } else if (next == 0) {
            number(records, 1);
            next = 1 + records.size();
        }
        return new Recovered(List.copyOf(records), segments.getFirst(), tail, List.copyOf(obsolete), next);
    }

    /** Numbers format 1's records, which do not say their indexes, from {@code first}. */
    private static void number(List<LogRecord> records, long first) {
        for (int i = 0; i < records.size(); i++) {
            records.set(i, records.get(i).at(first + i));
        }
    }

    /**
     * The index segment {@code segment} begins at; {@link Long#MAX_VALUE} if it says none, being of format 1 or not yet
     * having its header: such a segment replaces nothing.
     *
     * @throws LogCorruptedException if its header is damaged
     * @throws java.io.FileNotFoundException if the segment has been deleted
     */
    public static long firstIndex(FileIO io, long segment) throws IOException {
        byte[] bytes;
        try (ReadFile f = io.openRead(LogFormat.segmentName(segment))) {
            bytes = new byte[(int) Math.min(f.size(), LogFormat.HEADER_FRAME_BYTES)];
            f.read(0, bytes, 0, bytes.length);
        }
        if (!(Frames.read(bytes, 0, bytes.length, bytes.length) instanceof Frames.Frame h)
                || h.type() != LogFormat.HEADER) {
            if (bytes.length < LogFormat.HEADER_FRAME_BYTES) {
                return Long.MAX_VALUE;
            }
            throw new LogCorruptedException("segment " + segment + " has no valid header");
        }
        long first = LogFormat.readHeader(h.payload(), segment).firstIndex();
        return first == 0 ? Long.MAX_VALUE : first;
    }

    /**
     * The term of the first record of the sealed segment {@code segment}, in format 2, read without the rest of it; -1
     * if it has no record.
     *
     * @throws LogCorruptedException if that record is damaged
     */
    public static long firstTerm(FileIO io, LogConfig config, long segment) throws IOException {
        int most = config.maxRecordBytes() + LogFormat.MAX_PLACE_BYTES;
        try (ReadFile f = io.openRead(LogFormat.segmentName(segment))) {
            long rest = f.size() - LogFormat.HEADER_FRAME_BYTES;
            for (int size = 4 << 10; ; size = Frames.size(most)) {
                byte[] bytes = new byte[(int) Math.min(rest, size)];
                f.read(LogFormat.HEADER_FRAME_BYTES, bytes, 0, bytes.length);
                Frames.Read read = Frames.read(bytes, 0, bytes.length, most);
                if (read instanceof Frames.Frame r) {
                    if (r.type() == LogFormat.SEAL) {
                        return -1;
                    }
                    try {
                        ByteReader in = new ByteReader(r.payload());
                        Varint.read(in);
                        return Varint.read(in);
                    } catch (MalformedException e) {
                        throw new LogCorruptedException("segment " + segment + "'s first record: " + e.getMessage());
                    }
                }
                if (!(read instanceof Frames.Truncated) || bytes.length == rest || size > 4 << 10) {
                    throw new LogCorruptedException("segment " + segment + "'s first record: " + describe(read));
                }
            }
        }
    }

    /**
     * Reads one segment's records again, for a reader of the log kept for changefeeds (slice 5 plan §6.5). A sealed
     * segment must be whole. The segment being written ({@code open}) is read up to the first record not yet whole on
     * disk: a record appended after the caller's last force may be half there, and is left out with what follows. Records
     * a later segment replaced are among them: this reads one file, and it is for the caller to leave those out.
     *
     * @throws java.io.FileNotFoundException if the segment has been deleted
     * @throws LogCorruptedException if a sealed segment is damaged
     */
    public static List<LogRecord> read(FileIO io, LogConfig config, long segment, boolean open) throws IOException {
        List<LogRecord> records = new ArrayList<>();
        readSegment(io.readAll(LogFormat.segmentName(segment)), segment, open, config, records);
        return records;
    }

    /** A segment as read: its header, {@code null} if it has none, and where it ends. */
    private record Segment(LogFormat.Header header, Tail tail) {
    }

    private static Segment readSegment(byte[] bytes, long segment, boolean last, LogConfig config,
                                    List<LogRecord> into) throws LogCorruptedException {
        Frames.Read header = Frames.read(bytes, 0, bytes.length, config.maxRecordBytes());
        if (!(header instanceof Frames.Frame h) || h.type() != LogFormat.HEADER) {
            // The header is forced before anything is written behind it: only a file no longer than a header can
            // have lost it to a crash.
            if (last && bytes.length <= LogFormat.HEADER_FRAME_BYTES) {
                return new Segment(null, new Tail(TailState.HEADERLESS, segment, 0, bytes.length, 0));
            }
            throw new LogCorruptedException("segment " + segment + " has no valid header: " + describe(header));
        }
        LogFormat.Header head = LogFormat.readHeader(h.payload(), segment);
        boolean placed = head.format() > 1;
        int at = h.end();
        long count = 0;
        long lastTerm = 0;
        while (true) {
            Frames.Read read = Frames.read(bytes, at, bytes.length,
                    config.maxRecordBytes() + (placed ? LogFormat.MAX_PLACE_BYTES : 0));
            if (read instanceof Frames.Frame f) {
                if (f.type() == LogFormat.SEAL) {
                    LogFormat.checkSeal(f.payload(), segment, count);
                    if (f.end() != bytes.length) {
                        throw new LogCorruptedException("segment " + segment + " has bytes after its seal");
                    }
                    return new Segment(head, new Tail(TailState.SEALED, segment, f.end(), bytes.length, count));
                }
                if (!LogFormat.isRecordType(f.type()) || !placed && f.type() != LogFormat.COMMIT) {
                    throw new LogCorruptedException("segment " + segment + " holds a record of unknown type "
                            + f.type() + " at " + at + ", perhaps from a newer build");
                }
                LogRecord r;
                try {
                    long index = 0;
                    long term = 0;
                    byte[] payload = f.payload();
                    if (placed) {
                        ByteReader in = new ByteReader(payload);
                        index = Varint.read(in);
                        term = Varint.read(in);
                        payload = in.readBytes(in.remaining());
                        if (index != head.firstIndex() + count || term < lastTerm) {
                            throw new MalformedException("a record of index " + index + " and term " + term
                                    + ", where index " + (head.firstIndex() + count) + " and a term from " + lastTerm
                                    + " should be");
                        }
                        lastTerm = term;
                    }
                    r = new LogRecord(new LogPosition(segment, at), index, term, f.type(), payload);
                    if (f.type() == LogFormat.COMMIT) {
                        r.commit();
                    } else {
                        r.lease();
                    }
                } catch (MalformedException e) {
                    throw new LogCorruptedException("segment " + segment + " at " + at + ": " + e.getMessage());
                }
                into.add(r);
                count++;
                at = f.end();
            } else if (last) {
                return new Segment(head, new Tail(TailState.OPEN, segment, at, bytes.length, count));   // or torn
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
