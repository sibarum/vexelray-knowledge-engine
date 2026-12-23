package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.log.LogRecovery;
import dev.vexelray.knowledge.storage.log.LogWriter;
import dev.vexelray.knowledge.api.Timestamp;

import java.io.Closeable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * One shard's storage (slice 1 plan §7.3): the write-ahead log, the memtables and the segments, with flush, merge
 * and GC as step methods that something else calls. It owns no threads.
 *
 * <ul>
 *   <li><b>Writing</b> is the sequencer's: {@link #append} commits to the log, {@link #force} once (group commit),
 *       then {@link #apply} each to the active memtable. A memtable that grows past its size is frozen.</li>
 *   <li><b>Reading</b> is anyone's, at any snapshot: {@link #get} and {@link #scan} merge the active memtable, the
 *       frozen ones and the segments, newest first. Whether a snapshot may be read yet (the applied watermark) is
 *       the caller's business.</li>
 *   <li><b>{@link #flushStep()}</b> writes the oldest frozen memtable as a segment, then a manifest naming it and the
 *       log position it covers, then deletes log segments nothing needs: wholly covered, below every index file's
 *       hold, and below the {@linkplain #logPin pin}.</li>
 *   <li><b>Index files</b> (slice 4 plan §7.5) are derived structures checkpointed by their owners:
 *       {@link #writeIndexFile} writes one, {@link #switchIndexFile} names it in the manifest with the log position its
 *       catch-up starts at, and the replaced one is deleted. The store never reads them on open.</li>
 *   <li><b>{@link #compactStep(Timestamp)}</b> merges a size-tiered run of segments into one, keeping for each key
 *       every version above the GC horizon and the newest at or below it, and dropping that one too if it is a
 *       tombstone and the run reaches the oldest segment, so it hides nothing older.</li>
 *   <li><b>{@link #open}</b> recovers: reads the manifest, deletes segments and index files it does not name, opens
 *       the segments, reads the log from the first segment the manifest needs, and replays it after the covered
 *       position.</li>
 * </ul>
 *
 * After an {@link IOException} from a write, a force or a step, the store is failed and refuses further writes and
 * steps; reopen it to recover.
 */
public final class VersionStore implements Closeable {

    /** A live segment and its readers: deleted once obsolete and no reader holds it. */
    private static final class Segment {
        final SegmentFile file;
        /** One for the view that holds it, one per reader; -1 once closed. */
        final AtomicInteger refs = new AtomicInteger(1);

        Segment(SegmentFile file) {
            this.file = file;
        }

        boolean retain() {
            while (true) {
                int r = refs.get();
                if (r <= 0) {
                    return false;
                }
                if (refs.compareAndSet(r, r + 1)) {
                    return true;
                }
            }
        }

        void release() {
            refs.decrementAndGet();
        }
    }

    /** What a reader sees: never changed, only replaced. Newest data first in both lists. */
    private record View(Memtable active, List<Memtable> frozen, List<Segment> segments) {
    }

    /** A view a reader holds, with its segments retained. */
    private final class Held implements Closeable {
        final View view;
        boolean released;

        Held(View view) {
            this.view = view;
        }

        List<VersionSource> memtables() {
            List<VersionSource> s = new ArrayList<>();
            s.add(view.active);
            s.addAll(view.frozen);
            return s;
        }

        List<VersionSource> sources() {
            List<VersionSource> s = memtables();
            for (Segment seg : view.segments) {
                s.add(seg.file);
            }
            return s;
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                for (Segment seg : view.segments) {
                    seg.release();
                }
            }
        }
    }

    private static final Version BEFORE_ALL = Version.seek(-1, new byte[0], Timestamp.MAX);

    private final FileIO io;
    private final StoreConfig config;
    private final LogWriter log;
    private final LogRecovery.Recovered recovered;
    private volatile View view;
    private Manifest manifest;
    private long nextSegment;
    private long nextIndexFile = 1;
    private final List<Segment> obsolete = new ArrayList<>();
    /** Held to apply a commit, and to begin following. Taken before this store's own lock, never after. */
    private final Object applying = new Object();
    /** A record in the log and not yet applied. */
    private record Waiting(Covered at, int type, byte[] payload) {
    }

    /** Guarded by {@code applying}: what was appended and not yet applied, in log order. */
    private final ArrayDeque<Waiting> appended = new ArrayDeque<>();
    /** Guarded by {@code applying}: the index of the last record applied, or in the segments; 0 if none. */
    private long appliedIndex;
    /** What recovery read and knew to be committed. */
    private List<LogRecord> replayed = List.of();
    /** Where the log a replica may send from begins: the record before its first. */
    private List<Place> terms = List.of(new Place(0, 0));
    /** What a replica keeps the log from, for the others. */
    private volatile long keptFrom = Long.MAX_VALUE;
    /** Guarded by this: a copy has taken this store's place on disk, and it is over. */
    private volatile boolean replaced;
    /** The last sealed log segment read for {@link #readLog(long, long, int)}, and its records. */
    private long readSegment;
    private List<LogRecord> readRecords = List.of();
    /** Guarded by {@code applying}: the highest lease the log has held, among the records applied. */
    private Timestamp lease = Timestamp.ZERO;
    /** The index each log segment begins at, once asked for ({@link LogRecovery#firstIndex}): a header never changes. */
    private final Map<Long, Long> firstIndexes = new ConcurrentHashMap<>();
    private final List<Changes> followed = new CopyOnWriteArrayList<>();
    private volatile boolean failed;
    private volatile Runnable frozenWake = () -> { };
    private volatile Runnable segmentWake = () -> { };

    private VersionStore(FileIO io, StoreConfig config, LogWriter log, LogRecovery.Recovered recovered,
                         Manifest manifest, List<Segment> segments, long nextSegment) {
        this.io = io;
        this.config = config;
        this.log = log;
        this.recovered = recovered;
        this.manifest = manifest;
        this.nextSegment = nextSegment;
        this.view = new View(new Memtable(), List.of(), List.copyOf(segments));
    }

    /**
     * Opens the store in {@code io}, recovering it.
     *
     * @throws StoreCorruptedException if the manifest or a segment it names is damaged or missing
     * @throws dev.vexelray.knowledge.storage.log.LogCorruptedException if the log is
     */
    public static VersionStore open(FileIO io, StoreConfig config) throws IOException {
        io.delete(Manifest.TEMP);
        io.delete(Vote.TEMP);
        Manifest manifest = Manifest.read(io);

        Set<Long> live = new HashSet<>(manifest.segments());
        Set<Long> liveIndexes = new HashSet<>();
        for (IndexFile f : manifest.indexFiles()) {
            liveIndexes.add(f.number());
        }
        long highest = 0;
        long highestIndex = 0;
        for (String name : io.list()) {
            long n = SegmentFile.number(name);
            if (n > 0) {
                highest = Math.max(highest, n);
                if (!live.contains(n)) {
                    io.delete(name);          // a flush or compaction that never reached the manifest, or an obsolete one
                }
            }
            long x = indexFileNumber(name);
            if (x > 0) {
                highestIndex = Math.max(highestIndex, x);
                if (!liveIndexes.contains(x)) {
                    io.delete(name);          // a checkpoint that never reached the manifest, or a replaced one
                }
            }
        }
        for (long x : liveIndexes) {
            highestIndex = Math.max(highestIndex, x);
        }
        List<Segment> segments = new ArrayList<>();
        try {
            for (long n : manifest.segments()) {
                highest = Math.max(highest, n);
                try {
                    segments.add(new Segment(SegmentFile.open(io, n)));
                } catch (FileNotFoundException e) {
                    throw new StoreCorruptedException("the manifest names segment " + n + ", which is missing");
                }
            }
            io.syncDirectory();
            boolean anew = manifest.covered() != null && manifest.covered().beginsAnew();
            LogRecovery.Recovered rec = LogRecovery.recover(io, config.log(), manifest.logFrom(),
                    anew ? manifest.covered().index() + 1 : 0);
            if (anew) {
                for (long s : rec.obsolete()) {
                    io.delete(LogFormat.segmentName(s));      // the log before the copy, which does not go on in this one
                }
            }
            manifest = placed(manifest, rec);
            Covered covered = manifest.covered();
            // The segments below are not read, but not deleted here either: a changefeed may keep them for its window
            // (slice 5 plan §6.5), and its pin is not set until the store is open. The next deletion takes what no pin
            // keeps.
            LogWriter log = LogWriter.open(io, config.log(), rec);
            VersionStore store = new VersionStore(io, config, log, rec, manifest, segments, highest + 1);
            store.nextIndexFile = highestIndex + 1;
            if (covered != null) {
                store.lease = covered.lease();
                store.appliedIndex = covered.index();
                if (log.term() < covered.term()) {
                    log.term(covered.term());
                }
            }
            // One replica is a majority of one: all it finds in its log is committed. One of several knows it only of
            // what it had applied and flushed, and holds the rest until the core says.
            boolean alone = !store.replicated();
            List<LogRecord> replayed = new ArrayList<>();
            for (LogRecord r : rec.records()) {
                boolean flushed = r.index() <= store.appliedIndex;
                if (flushed || alone) {
                    replayed.add(r);
                }
                if (!flushed) {
                    store.appended.add(new Waiting(new Covered(r.position(), r.index(), r.term(), Timestamp.ZERO),
                            r.type(), r.payload()));
                }
            }
            if (alone) {
                store.applyUpTo(rec.nextIndex() - 1);
            } else {
                store.keptFrom = 0;
            }
            store.replayed = List.copyOf(replayed);
            if (!alone) {
                store.terms = store.findTerms();
            }
            return store;
        } catch (IOException | RuntimeException e) {
            for (Segment s : segments) {
                s.file.close();
            }
            throw e;
        }
    }

    /**
     * {@code manifest}, its coverage's place in the shard's log filled in if it was read in a format that gave the
     * position alone, and checked against the log if not.
     */
    private static Manifest placed(Manifest manifest, LogRecovery.Recovered rec) throws StoreCorruptedException {
        Covered c = manifest.covered();
        if (c == null) {
            return manifest;
        }
        if (c.index() > 0) {
            if (c.index() >= rec.nextIndex()) {
                throw new StoreCorruptedException("the manifest covers the log through index " + c.index()
                        + ", but it ends at " + (rec.nextIndex() - 1));
            }
            return manifest;
        }
        for (LogRecord r : rec.records()) {
            if (r.position().equals(c.position())) {
                return manifest.covering(new Covered(c.position(), r.index(), r.term(), c.lease()));
            }
        }
        throw new StoreCorruptedException("the manifest covers the log through " + c.position()
                + ", where no record starts");
    }

    /** What recovery read from the log, all of it, including commits already in segments. */
    public LogRecovery.Recovered recovered() {
        return recovered;
    }

    /**
     * What recovery read and knew to be committed, including commits already in segments. One of several replicas may
     * have found more in its log, which it applies once told ({@link #applyUpTo}).
     */
    public List<LogRecord> replayed() {
        return replayed;
    }

    // ---- replicas (slice 7 plan §6.3) ----

    /** A record's place in the shard's log. */
    public record Place(long index, long term) {
    }

    /**
     * Makes the closed store in {@code io} one of {@code replicas}, in place of whatever it was. Whether its log has all
     * that was acknowledged is for the caller to know (slice 7 plan N-7).
     */
    public static void form(FileIO io, Replicas replicas) throws IOException {
        Manifest.read(io).withReplicas(replicas).write(io);
    }

    /** Whether {@code io} holds no store: neither a manifest nor any log or segment. */
    public static boolean isEmpty(FileIO io) throws IOException {
        for (String name : io.list()) {
            if (name.equals(Manifest.NAME) || LogFormat.segmentNumber(name) >= 0 || SegmentFile.number(name) > 0) {
                return false;
            }
        }
        return true;
    }

    /** The replicas the closed store in {@code io} is one of; {@code null} if it was never formed. */
    public static Replicas replicas(FileIO io) throws IOException {
        return Manifest.read(io).replicas();
    }

    /** The replicas this store is one of; {@code null} if it was never formed. */
    public synchronized Replicas replicas() {
        return manifest.replicas();
    }

    private boolean replicated() {
        return manifest.replicas() != null && manifest.replicas().members().size() > 1;
    }

    /**
     * The terms of the log as it was opened, for one of several replicas: first the record after which the log can be
     * sent to another, then each record that begins a term. Of the log before what recovery read, this reads the first
     * record of each segment, and all of those in which the term changes: terms only rise.
     */
    public List<Place> terms() {
        return terms;
    }

    private List<Place> findTerms() throws IOException {
        Covered covered = manifest.covered();
        List<LogRecord> records = recovered.records();
        List<Place> found = new ArrayList<>();              // backwards
        for (int i = records.size() - 1; i > 0; i--) {
            if (records.get(i).term() != records.get(i - 1).term()) {
                found.add(new Place(records.get(i).index(), records.get(i).term()));
            }
        }
        if (covered != null && (records.isEmpty() || records.getFirst().index() > covered.index())) {
            Place base = new Place(covered.index(), covered.term());        // after a copy, there is none before
            if (!records.isEmpty() && records.getFirst().term() != base.term()) {
                found.add(new Place(records.getFirst().index(), records.getFirst().term()));
            }
            found.add(base);
            return List.copyOf(found.reversed());
        }
        if (records.isEmpty()) {
            return List.of(new Place(0, 0));
        }
        Place first = new Place(records.getFirst().index(), records.getFirst().term());
        List<Long> before = logSegments();
        before.removeIf(s -> s >= records.getFirst().position().segment());
        for (long s : before.reversed()) {
            long index = firstIndex(s);
            if (index == Long.MAX_VALUE) {
                break;                                      // format 1 says neither index nor term
            }
            if (index >= first.index()) {
                continue;                                   // every record of it was replaced
            }
            long term = LogRecovery.firstTerm(io, config.log(), s);
            if (term != first.term()) {
                List<LogRecord> own = readLog(s);           // without what later segments replaced
                if (own.getLast().term() != first.term()) {
                    found.add(first);
                }
                for (int i = own.size() - 1; i > 0; i--) {
                    if (own.get(i).term() != own.get(i - 1).term()) {
                        found.add(new Place(own.get(i).index(), own.get(i).term()));
                    }
                }
            }
            first = new Place(index, term);
        }
        found.add(first);
        if (first.index() == 1) {
            found.add(new Place(0, 0));
        }
        return List.copyOf(found.reversed());
    }

    /** The last record's term, or that of the last one covered; 0 if there is none. */
    public long lastTerm() {
        return log.term();
    }

    /** The last record in the log, applied or not. */
    public long lastIndex() {
        return log.nextIndex() - 1;
    }

    /** The last record applied, or in the segments; 0 if none. */
    public long appliedIndex() {
        synchronized (applying) {
            return appliedIndex;
        }
    }

    /** The highest lease in the log, whether its record is applied or not. */
    public Timestamp highestLease() {
        synchronized (applying) {
            Timestamp highest = lease;
            for (Waiting w : appended) {
                if (w.type == LogFormat.LEASE) {
                    highest = Timestamp.max(highest, LeaseRecord.decode(w.payload).until());
                }
            }
            return highest;
        }
    }

    /**
     * Drops every record from {@code index} on, none of which may have been applied: the next appended takes its place,
     * in {@code term}. Durable by itself.
     */
    public void replaceFrom(long index, long term) throws IOException {
        alive();
        try {
            synchronized (applying) {
                if (index <= appliedIndex) {
                    throw new IllegalStateException("replacing the log from index " + index + ", which is applied up to "
                            + appliedIndex);
                }
                while (!appended.isEmpty() && appended.getLast().at.index() >= index) {
                    appended.removeLast();
                }
            }
            readSegment = 0;
            readRecords = List.of();
            log.replaceFrom(index, term);
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /**
     * Applies the records up to {@code index}, which are committed and on disk. For whoever did not keep them; the
     * sequencer applies its own ({@link #apply(CommitRecord, LogPosition)}).
     *
     * @return those applied, in order
     */
    public List<LogRecord> applyUpTo(long index) throws IOException {
        alive();
        List<LogRecord> done = new ArrayList<>();
        synchronized (applying) {
            while (!appended.isEmpty() && appended.peek().at.index() <= index) {
                Waiting w = appended.remove();
                LogRecord r = new LogRecord(w.at.position(), w.at.index(), w.at.term(), w.type, w.payload);
                if (w.type == LogFormat.LEASE) {
                    apply(r.lease(), r.position(), r.index(), r.term());
                } else {
                    apply(r.commit(), r.position(), r.index(), r.term());
                }
                done.add(r);
            }
        }
        return done;
    }

    /**
     * The records from {@code from} to {@code to}, read from disk, stopping early once they come to {@code bytes} or at
     * the end of a log segment. The caller has kept them ({@link #keepLogFrom}) and forced them. One caller at a time.
     *
     * @return none if the log on disk does not have {@code from}
     */
    public List<LogRecord> readLog(long from, long to, int bytes) throws IOException {
        long s = segmentOf(from);
        if (s == 0) {
            return List.of();
        }
        List<LogRecord> records = s == readSegment ? readRecords : readLog(s);
        if (s < log.segment() && s != readSegment) {
            readSegment = s;
            readRecords = records;
        }
        List<LogRecord> out = new ArrayList<>();
        long size = 0;
        int i = records.isEmpty() ? 0 : (int) (from - records.getFirst().index());
        for (; i >= 0 && i < records.size() && records.get(i).index() <= to && (out.isEmpty() || size < bytes); i++) {
            out.add(records.get(i));
            size += records.get(i).payload().length;
        }
        return out;
    }

    /** The log segment that has record {@code index}: the last that begins at or before it. 0 if none says so. */
    public long segmentOf(long index) throws IOException {
        List<Long> present = logSegments();
        for (int i = present.size() - 1; i >= 0; i--) {
            if (firstIndex(present.get(i)) <= index) {
                return present.get(i);
            }
        }
        return 0;
    }

    /** The first index of log segment {@code segment}; {@link Long#MAX_VALUE} if it does not say. */
    public long firstIndexOf(long segment) throws IOException {
        return firstIndex(segment);
    }

    /** The oldest log segment from which on the log takes no more than {@code bytes}, or the one being written. */
    public long logWithin(long bytes) throws IOException {
        List<Long> present = logSegments();
        long total = 0;
        long first = log.segment();
        for (int i = present.size() - 1; i >= 0; i--) {
            total += io.size(LogFormat.segmentName(present.get(i)));
            if (total > bytes) {
                break;
            }
            first = present.get(i);
        }
        return first;
    }

    /** How many bytes of log there are from the segment that has record {@code index} on. */
    public long logBytesFrom(long index) throws IOException {
        long from = segmentOf(index);
        long total = 0;
        for (long s : logSegments()) {
            if (s >= from) {
                total += io.size(LogFormat.segmentName(s));
            }
        }
        return total;
    }

    /** Keeps the log from {@code segment} on for the other replicas, beside whatever else needs it. Never falls. */
    public void keepLogFrom(long segment) {
        keptFrom = Math.max(keptFrom, segment);
    }

    /** The first log segment needed here, by a flush, an index file or a pin, whatever the other replicas need. */
    public long logNeeded() {
        long from;
        synchronized (this) {
            from = manifest.logFrom();
        }
        for (java.util.function.LongSupplier pin : logPins) {
            from = Math.min(from, pin.getAsLong());
        }
        return from;
    }

    // ---- copies (slice 7 plan N-8) ----

    /**
     * This store's segments as they are now, held so that they can be sent to another replica: everything applied up to
     * {@link #index}. Compaction may go on; the files stay until this is closed.
     */
    public final class CopyOut implements Closeable {
        private final Held held;
        private final Covered covered;

        private CopyOut(Held held, Covered covered) {
            this.held = held;
            this.covered = covered;
        }

        public long index() {
            return covered.index();
        }

        public long term() {
            return covered.term();
        }

        public Timestamp lease() {
            return covered.lease();
        }

        /** Each file's size, newest data first. */
        public List<Long> sizes() {
            return held.view.segments.stream().map(s -> s.file.size()).toList();
        }

        /** The bytes of file {@code file} from {@code offset} on, at most {@code max}; none at its end. */
        public byte[] read(int file, long offset, int max) throws IOException {
            SegmentFile f = held.view.segments.get(file).file;
            byte[] bytes = new byte[(int) Math.max(0, Math.min(max, f.size() - offset))];
            if (bytes.length > 0) {
                try (dev.vexelray.knowledge.storage.io.ReadFile in = io.openRead(SegmentFile.name(f.number()))) {
                    in.read(offset, bytes, 0, bytes.length);
                }
            }
            return bytes;
        }

        @Override
        public void close() {
            held.close();
        }
    }

    /** A copy to send; {@code null} while nothing has been flushed. */
    public synchronized CopyOut copyOut() {
        return manifest.covered() == null ? null : new CopyOut(hold(), manifest.covered());
    }

    /**
     * Another replica's segments on their way to take this store's place. Its files are written beside the live ones and
     * named by nothing, so a crash leaves them for the next open to delete; {@link #finish} replaces the manifest, which
     * is the whole of the switch.
     */
    public final class CopyIn implements Closeable {
        private final long index;
        private final long term;
        private final Timestamp lease;
        private final List<Long> sizes;
        private final List<Long> numbers = new ArrayList<>();
        private dev.vexelray.knowledge.storage.io.AppendFile open;
        private int file;
        private long offset;
        /** The file's trailer, which names the segment by the sender's number: written last, with this store's. */
        private final byte[] trailer = new byte[SegmentFile.TRAILER_BYTES];

        private CopyIn(long index, long term, Timestamp lease, List<Long> sizes) throws IOException {
            for (long size : sizes) {
                if (size < SegmentFile.TRAILER_BYTES) {
                    throw new IllegalArgumentException("a copy with a file of " + size + " bytes");
                }
            }
            this.index = index;
            this.term = term;
            this.lease = lease;
            this.sizes = List.copyOf(sizes);
            begin();
        }

        /** Opens the next file that has any bytes. */
        private void begin() throws IOException {
            if (file < sizes.size()) {
                long n;
                synchronized (VersionStore.this) {
                    n = nextSegment++;
                }
                numbers.add(n);
                open = io.create(SegmentFile.name(n));
                offset = 0;
            }
        }

        /** Whether every file is here whole. */
        public boolean complete() {
            return file == sizes.size();
        }

        /** The file the next bytes are of. */
        public int file() {
            return file;
        }

        /** Where in it they begin. */
        public long offset() {
            return offset;
        }

        /**
         * Takes the bytes at {@link #file} and {@link #offset}.
         *
         * @throws StoreCorruptedException if they end a file whose trailer is damaged; the copy is to be given up
         */
        public void write(byte[] bytes) throws IOException {
            if (complete() || bytes.length == 0 || bytes.length > sizes.get(file) - offset) {
                throw new IllegalArgumentException(bytes.length + " bytes of a copy at " + offset + " of file " + file
                        + " of " + sizes);
            }
            long body = sizes.get(file) - SegmentFile.TRAILER_BYTES;
            int before = (int) Math.max(0, Math.min(bytes.length, body - offset));
            if (before > 0) {
                open.append(before == bytes.length ? bytes : java.util.Arrays.copyOf(bytes, before));
            }
            if (before < bytes.length) {
                System.arraycopy(bytes, before, trailer, (int) (offset + before - body), bytes.length - before);
            }
            offset += bytes.length;
            if (offset == sizes.get(file)) {
                open.append(SegmentFile.renumbered(trailer, numbers.getLast()));
                open.force();
                open.close();
                open = null;
                file++;
                begin();
            }
        }

        /**
         * Checks every file, and puts them in place of this store's segments and whole log, in one replacement of the
         * manifest. This store is then over: it is to be closed, and opened again.
         *
         * @throws StoreCorruptedException if a file is damaged; nothing has changed then
         */
        public void finish() throws IOException {
            if (!complete()) {
                throw new IllegalStateException("a copy without all of its files");
            }
            alive();
            for (long n : numbers) {
                SegmentFile f = SegmentFile.open(io, n);
                try {
                    for (Iterator<Version> it = f.from(BEFORE_ALL); it.hasNext(); ) {
                        it.next();                       // every block's checksum
                    }
                } catch (UncheckedIOException e) {
                    throw e.getCause();
                } finally {
                    f.close();
                }
            }
            io.syncDirectory();
            synchronized (VersionStore.this) {
                alive();
                replaced = true;
                failed = true;
                manifest.copied(Covered.anew(log.segment() + 1, index, term, lease), numbers).write(io);
            }
        }

        /** Gives the copy up, unless it is finished. */
        @Override
        public void close() throws IOException {
            if (open != null) {
                open.close();
            }
            if (!replaced) {
                for (long n : numbers) {
                    io.delete(SegmentFile.name(n));
                }
            }
        }
    }

    /**
     * Begins to take a copy of another replica's store, as its {@link CopyOut} describes it.
     */
    public CopyIn copyIn(long index, long term, Timestamp lease, List<Long> sizes) throws IOException {
        alive();
        return new CopyIn(index, term, lease, sizes);
    }

    // ---- writing: the sequencer's ----

    /**
     * Appends a commit to the log, in the term of the last record. Not durable until {@link #force()}; not visible
     * until {@link #apply}.
     */
    public LogPosition append(CommitRecord commit) throws IOException {
        return append(log.nextIndex(), log.term(), LogFormat.COMMIT, commit.encode());
    }

    /**
     * Appends a record of {@code term} to the log: a commit's or a lease's {@code payload}. Not durable until
     * {@link #force()}; of no effect until applied.
     *
     * @param index where it must land: the caller's count of the log and this one agree
     */
    public LogPosition append(long index, long term, int type, byte[] payload) throws IOException {
        alive();
        try {
            if (index != log.nextIndex()) {
                throw new IllegalStateException("appending at index " + index + ", where the next is "
                        + log.nextIndex());
            }
            log.term(term);
            LogPosition at = log.append(type, payload);
            synchronized (applying) {
                appended.add(new Waiting(new Covered(at, index, term, Timestamp.ZERO), type, payload));
            }
            return at;
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** Makes every commit appended so far durable. */
    public void force() throws IOException {
        alive();
        try {
            log.force();
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** Applies a durable commit, appended at {@code position}, to the active memtable: each in the order appended. */
    public void apply(CommitRecord commit, LogPosition position) throws IOException {
        alive();
        synchronized (applying) {
            Covered next = next(position);
            apply(commit, position, next.index(), next.term());
        }
    }

    /** Applies a durable lease, appended at {@code position}: in its place among the commits, as {@link #apply}. */
    public void apply(LeaseRecord granted, LogPosition position) throws IOException {
        alive();
        synchronized (applying) {
            Covered next = next(position);
            apply(granted, position, next.index(), next.term());
        }
    }

    /** Guarded by {@code applying}: takes the next record to apply, which must be the one at {@code position}. */
    private Covered next(LogPosition position) {
        Waiting next = appended.peek();
        if (next == null || !next.at.position().equals(position)) {
            throw new IllegalStateException("applying the record at " + position + ", where the next is "
                    + (next == null ? "none" : next.at.position()));
        }
        return appended.remove().at;
    }

    private void apply(LeaseRecord granted, LogPosition position, long index, long term) {
        lease = Timestamp.max(lease, granted.until());
        view.active.appliedThrough(new Covered(position, index, term, lease));
        appliedIndex = index;
    }

    /** The latest vote this replica gave; {@link Vote#NONE} if it never did. */
    public Vote vote() throws IOException {
        return Vote.read(io);
    }

    /** Replaces the vote, durably. */
    public void vote(Vote vote) throws IOException {
        alive();
        try {
            vote.write(io);
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /**
     * The newest timestamp of any version in the segments: {@link Timestamp#ZERO} if there is none, and
     * {@link Timestamp#MAX} if one is of a format that does not say.
     */
    public Timestamp newestInSegments() {
        Timestamp newest = Timestamp.ZERO;
        for (Segment s : view.segments) {
            newest = Timestamp.max(newest, s.file.newest());
        }
        return newest;
    }

    /** The highest lease the log has held, among the records applied: no leader served above it. */
    public Timestamp lease() {
        synchronized (applying) {
            return lease;
        }
    }

    private void apply(CommitRecord commit, LogPosition position, long index, long term) {
        synchronized (applying) {
            Memtable active = view.active;
            for (CommitRecord.Write w : commit.writes()) {
                active.add(new Version(w.objectId(), w.key(), commit.commitTs(), w.value()));
            }
            active.appliedThrough(new Covered(position, index, term, lease));
            appliedIndex = index;
            for (Changes c : followed) {
                for (CommitRecord.Write w : commit.writes()) {
                    if (c.covers(w.objectId())) {
                        c.note(commit.commitTs());
                        break;
                    }
                }
            }
            if (active.bytes() >= config.memtableBytes()) {
                freeze();
            }
        }
    }

    /**
     * Follows {@code objectIds}: from now on, whoever has the result knows when they changed without reading them
     * (slice 6 plan §6.11). This reads each of them once, whole. For a few small objects read far more often than they
     * are written, whose commits are applied in timestamp order: the catalog's.
     */
    public Changes follow(int... objectIds) throws IOException {
        synchronized (applying) {                        // so no commit is half applied, and none is missed between
            Timestamp newest = Timestamp.ZERO;
            for (int o : objectIds) {
                Timestamp t = newestTimestampIn(o, new byte[0], null);
                newest = t == null ? newest : Timestamp.max(newest, t);
            }
            Changes c = new Changes(objectIds, newest);
            followed.add(c);
            return c;
        }
    }

    /** Freezes the active memtable for flushing, if it holds anything. */
    public synchronized void freeze() {
        View v = view;
        if (v.active.isEmpty() && v.active.last() == null) {
            return;
        }
        List<Memtable> frozen = new ArrayList<>();
        frozen.add(v.active);
        frozen.addAll(v.frozen);
        view = new View(new Memtable(), List.copyOf(frozen), v.segments);
        frozenWake.run();
    }

    /**
     * Sets what is told when work is queued for the flusher, {@code frozen}, after a memtable is frozen, and for the
     * compactor, {@code segment}, after a flush writes a segment (slice R plan §6.1). Neither is told of what
     * {@link #open} recovered: whoever opens the store wakes both once. Each is called from the thread that queued
     * the work, perhaps holding this store's lock, and must not block.
     */
    public void wakeups(Runnable frozen, Runnable segment) {
        this.frozenWake = frozen;
        this.segmentWake = segment;
    }

    // ---- reading: anyone's ----

    /** The value of the newest version of {@code key} at or below {@code at}; {@code null} if none, or deleted. */
    public byte[] get(int objectId, byte[] key, Timestamp at) throws IOException {
        Version v = version(objectId, key, at);
        return v == null ? null : v.value();
    }

    /**
     * The commit timestamp of the newest version of {@code key}, a tombstone included; {@code null} if it has none.
     */
    public Timestamp newestTimestamp(int objectId, byte[] key) throws IOException {
        Version v = version(objectId, key, Timestamp.MAX);
        return v == null ? null : v.ts();
    }

    /**
     * {@link #newestTimestamp} if it is after {@code since}, else {@code null}. What commit validation asks: was this
     * key written after a snapshot? A segment holding nothing after {@code since} is not read, so validating against a
     * recent snapshot reads no files.
     */
    public Timestamp newestTimestampAfter(int objectId, byte[] key, Timestamp since) throws IOException {
        Version v = version(objectId, key, Timestamp.MAX, since);
        return v == null ? null : v.ts();
    }

    /**
     * The commit timestamp of the newest version of any key of {@code objectId} in {@code [from, to)}, tombstones
     * included; {@code null} if there is none.
     *
     * @param to the exclusive end; {@code null} for the end of the object
     */
    public Timestamp newestTimestampIn(int objectId, byte[] from, byte[] to) throws IOException {
        return newestTimestampInAfter(objectId, from, to, null);
    }

    /**
     * {@link #newestTimestampIn} if it is after {@code since}, else {@code null}. What a range guard asks (slice 2 plan
     * §7.4): was anything in this range written after a snapshot? GC keeps every version above the horizon, which is at
     * or below every open snapshot, so a write after a snapshot still being validated is never collected away. A
     * segment holding nothing after {@code since} is not read.
     *
     * @param since {@code null} for any
     */
    public Timestamp newestTimestampInAfter(int objectId, byte[] from, byte[] to, Timestamp since)
            throws IOException {
        try (Held held = hold()) {
            List<Iterator<Version>> its = new ArrayList<>();
            Version start = Version.seek(objectId, from, Timestamp.MAX);
            for (VersionSource s : held.memtables()) {
                its.add(s.from(start));
            }
            for (Segment s : held.view.segments) {
                if (since == null || s.file.newest().isAfter(since)) {
                    its.add(s.file.from(start));
                }
            }
            Timestamp newest = since;
            for (MergeIterator m = new MergeIterator(its); m.hasNext(); ) {
                Version v = m.next();
                if (v.objectId() != objectId || (to != null && Arrays.compareUnsigned(v.key(), to) >= 0)) {
                    break;
                }
                if (newest == null || v.ts().isAfter(newest)) {
                    newest = v.ts();
                }
            }
            return newest == since ? null : newest;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** The newest version of {@code key} at or below {@code at}, a tombstone included; {@code null} if none. */
    public Version version(int objectId, byte[] key, Timestamp at) throws IOException {
        return version(objectId, key, at, null);
    }

    /**
     * The newest version of {@code key} at or below {@code at} and after {@code since}, if that is given. A segment that
     * can hold none newer than the best found is not read; versions are not always applied in timestamp order (an index
     * build writes entries at its snapshot), so its place in the list does not say so, only its newest timestamp.
     */
    private Version version(int objectId, byte[] key, Timestamp at, Timestamp since) throws IOException {
        try (Held held = hold()) {
            Version best = null;
            Timestamp floor = since;
            for (VersionSource s : held.memtables()) {
                Iterator<Version> it = s.from(Version.seek(objectId, key, at));
                if (it.hasNext()) {
                    Version v = it.next();
                    if (v.objectId() == objectId && Arrays.equals(v.key(), key)
                            && (floor == null || v.ts().isAfter(floor))) {
                        best = v;
                        floor = v.ts();
                    }
                }
            }
            for (Segment s : held.view.segments) {
                if (floor != null && !s.file.newest().isAfter(floor)) {
                    continue;
                }
                Version v = s.file.version(objectId, key, at);
                if (v != null && (floor == null || v.ts().isAfter(floor))) {
                    best = v;
                    floor = v.ts();
                }
            }
            return best;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * The keys of {@code objectId} in {@code [from, to)} as of {@code at}, each with the value of its newest version
     * at or below {@code at}, deleted keys left out. Close the cursor.
     *
     * @param to the exclusive end; {@code null} for the end of the object
     */
    public Cursor scan(int objectId, byte[] from, byte[] to, Timestamp at) {
        Held held = hold();
        List<Iterator<Version>> its = new ArrayList<>();
        Version start = Version.seek(objectId, from, Timestamp.MAX);
        for (VersionSource s : held.sources()) {
            its.add(s.from(start));
        }
        return new Cursor(held, new MergeIterator(its), objectId, to, at);
    }

    /** A scan's position. Not thread-safe. */
    public static final class Cursor implements Closeable {

        private final Closeable held;
        private final MergeIterator versions;
        private final int objectId;
        private final byte[] to;
        private final Timestamp at;
        private Version peeked;
        private Version current;

        private Cursor(Closeable held, MergeIterator versions, int objectId, byte[] to, Timestamp at) {
            this.held = held;
            this.versions = versions;
            this.objectId = objectId;
            this.to = to;
            this.at = at;
        }

        /** Moves to the next live key; {@code false} at the end. */
        public boolean next() throws IOException {
            try {
                while (true) {
                    Version first = peek();
                    if (first == null || first.objectId() != objectId
                            || (to != null && Arrays.compareUnsigned(first.key(), to) >= 0)) {
                        current = null;
                        return false;
                    }
                    Version found = null;
                    for (Version v = peek(); v != null && v.sameKey(first); v = peek()) {
                        peeked = null;
                        if (found == null && v.ts().compareTo(at) <= 0) {
                            found = v;
                        }
                    }
                    if (found != null && !found.isTombstone()) {
                        current = found;
                        return true;
                    }
                }
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        }

        private Version peek() {
            if (peeked == null && versions.hasNext()) {
                peeked = versions.next();
            }
            return peeked;
        }

        public byte[] key() {
            return current().key().clone();
        }

        public byte[] value() {
            return current().value().clone();
        }

        /** The commit timestamp of the version read. */
        public Timestamp ts() {
            return current().ts();
        }

        private Version current() {
            if (current == null) {
                throw new NoSuchElementException();
            }
            return current;
        }

        @Override
        public void close() throws IOException {
            held.close();
        }
    }

    // ---- steps: the flusher's and the compactor's ----

    /**
     * Flushes the oldest frozen memtable: writes it as a segment, then a manifest naming the segment and covering the
     * log through its last commit, then deletes the log segments that covers wholly.
     *
     * @return whether there was one to flush
     */
    public boolean flushStep() throws IOException {
        if (replaced) {
            return false;
        }
        alive();
        try {
            deleteUnused();
            Memtable m;
            long n;
            synchronized (this) {
                View v = view;
                if (v.frozen.isEmpty()) {
                    return false;
                }
                m = v.frozen.getLast();
                n = nextSegment++;
            }
            Segment segment = null;
            if (!m.isEmpty()) {
                SegmentFile.write(io, n, m.all(), config.blockBytes());
                io.syncDirectory();               // the segment's name is durable before a manifest names it
                segment = new Segment(SegmentFile.open(io, n));
            }
            Covered covered;
            synchronized (this) {
                if (replaced) {
                    return false;
                }
                View v = view;
                List<Segment> segments = new ArrayList<>();
                if (segment != null) {
                    segments.add(segment);
                }
                segments.addAll(v.segments);
                covered = m.last() != null ? m.last() : manifest.covered();
                Manifest next = manifest.next(covered, numbers(segments));
                next.write(io);
                manifest = next;
                List<Memtable> frozen = new ArrayList<>(v.frozen);
                frozen.remove(m);
                view = new View(v.active, List.copyOf(frozen), List.copyOf(segments));
            }
            deleteLogBefore(logFrom());
            if (segment != null) {
                segmentWake.run();
            }
            return true;
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /**
     * Merges one size-tiered run of segments, if one is due (slice 1 plan §7.3), collecting garbage below
     * {@code horizon}: min(oldest open snapshot, now − R). No snapshot below the horizon may be read afterwards.
     *
     * @return whether a run was merged
     */
    public boolean compactStep(Timestamp horizon) throws IOException {
        if (replaced) {
            return false;
        }
        alive();
        int[] run;
        synchronized (this) {
            run = chooseRun(view.segments);
        }
        return run != null && compact(run[0], run[1], horizon);
    }

    /** Merges every segment into one, collecting garbage below {@code horizon}. */
    public boolean compactAll(Timestamp horizon) throws IOException {
        alive();
        int count;
        synchronized (this) {
            count = view.segments.size();
        }
        return count > 0 && compact(0, count, horizon);
    }

    /** Merges segments {@code [from, to)} of the newest-first list. Only the compactor removes segments. */
    boolean compact(int from, int to, Timestamp horizon) throws IOException {
        try {
            deleteUnused();
            List<Segment> run;
            boolean reachesOldest;
            long n;
            synchronized (this) {
                List<Segment> segments = view.segments;
                run = List.copyOf(segments.subList(from, to));
                reachesOldest = to == segments.size();
                n = nextSegment++;
            }
            List<Iterator<Version>> its = new ArrayList<>();
            for (Segment s : run) {
                its.add(s.file.from(BEFORE_ALL));
            }
            Iterator<Version> kept = new Collector(new MergeIterator(its), horizon, reachesOldest);
            Segment output = null;
            long written = SegmentFile.write(io, n, kept, config.blockBytes());
            if (written > 0) {
                io.syncDirectory();
                output = new Segment(SegmentFile.open(io, n));
            } else {
                io.delete(SegmentFile.name(n));
            }
            synchronized (this) {
                if (replaced) {
                    return false;
                }
                View v = view;
                List<Segment> segments = new ArrayList<>(v.segments);
                int at = segments.indexOf(run.getFirst());       // flushes only add at the front
                segments.subList(at, at + run.size()).clear();
                if (output != null) {
                    segments.add(at, output);
                }
                Manifest next = manifest.next(manifest.covered(), numbers(segments));
                next.write(io);
                manifest = next;
                view = new View(v.active, v.frozen, List.copyOf(segments));
                for (Segment s : run) {
                    s.release();                                  // the view's reference
                    obsolete.add(s);
                }
            }
            deleteUnused();
            return true;
        } catch (UncheckedIOException e) {
            failed = true;
            throw e.getCause();
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /**
     * Garbage collection over one key's versions at a time (slice 1 plan §7.3): every version above the horizon, the
     * newest at or below it, and not even that if it is a tombstone and nothing older can exist.
     */
    private static final class Collector implements Iterator<Version> {
        private final Iterator<Version> in;
        private final Timestamp horizon;
        private final boolean reachesOldest;
        private Version previous;
        private boolean keptAtOrBelow;
        private Version next;

        Collector(Iterator<Version> in, Timestamp horizon, boolean reachesOldest) {
            this.in = in;
            this.horizon = horizon;
            this.reachesOldest = reachesOldest;
            this.next = advance();
        }

        private Version advance() {
            while (in.hasNext()) {
                Version v = in.next();
                if (previous == null || !v.sameKey(previous)) {
                    keptAtOrBelow = false;
                }
                previous = v;
                if (v.ts().isAfter(horizon)) {
                    return v;
                }
                if (!keptAtOrBelow) {
                    keptAtOrBelow = true;
                    if (!(v.isTombstone() && reachesOldest)) {
                        return v;
                    }
                }
            }
            return null;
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
    }

    /** The cheapest run of {@code compactionWidth} adjacent segments due to merge, as {@code [from, to)}; or null. */
    private int[] chooseRun(List<Segment> segments) {
        int width = config.compactionWidth();
        int[] tier = null;
        int[] any = null;
        long tierCost = Long.MAX_VALUE;
        long anyCost = Long.MAX_VALUE;
        for (int i = 0; i + width <= segments.size(); i++) {
            long min = Long.MAX_VALUE;
            long max = 0;
            long total = 0;
            for (Segment s : segments.subList(i, i + width)) {
                min = Math.min(min, s.file.size());
                max = Math.max(max, s.file.size());
                total += s.file.size();
            }
            if (max <= config.sizeRatio() * min && total < tierCost) {
                tier = new int[] {i, i + width};
                tierCost = total;
            }
            if (total < anyCost) {
                any = new int[] {i, i + width};
                anyCost = total;
            }
        }
        if (tier != null) {
            return tier;
        }
        return segments.size() > config.maxSegments() ? any : null;
    }

    /** Closes and deletes obsolete segments no reader holds any more. */
    private synchronized void deleteUnused() throws IOException {
        for (Iterator<Segment> it = obsolete.iterator(); it.hasNext(); ) {
            Segment s = it.next();
            if (s.refs.compareAndSet(0, -1)) {
                s.file.close();
                io.delete(SegmentFile.name(s.file.number()));
                it.remove();
            }
        }
    }

    private Held hold() {
        while (true) {
            View v = view;
            List<Segment> got = new ArrayList<>();
            boolean ok = true;
            for (Segment s : v.segments) {
                if (s.retain()) {
                    got.add(s);
                } else {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return new Held(v);
            }
            for (Segment s : got) {
                s.release();
            }
        }
    }

    private static List<Long> numbers(List<Segment> segments) {
        return segments.stream().map(s -> s.file.number()).toList();
    }

    /** The first log segment still needed: here, or by another replica. */
    private long logFrom() {
        return Math.min(logNeeded(), keptFrom);
    }

    private final List<java.util.function.LongSupplier> logPins = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Keeps the log from the segment {@code pin} answers on, as well as what the manifest needs and what every other
     * pin keeps: for an owner that may yet name a position there in an index file, or a changefeed's window. Its
     * answer must never fall: a segment deleted is gone.
     */
    public void logPin(java.util.function.LongSupplier pin) {
        logPins.add(pin);
    }

    /**
     * Deletes the log segments below {@code from}: those no flush, index file or pin needs any more. Oldest first, so a
     * crash part way leaves the segments kept a run without a gap.
     */
    private void deleteLogBefore(long from) throws IOException {
        List<Long> below = new ArrayList<>();
        for (String name : io.list()) {
            long s = LogFormat.segmentNumber(name);
            if (s > 0 && s < from) {
                below.add(s);
            }
        }
        below.sort(null);
        for (long s : below) {
            io.delete(LogFormat.segmentName(s));
            firstIndexes.remove(s);
        }
    }

    // ---- the log kept for changefeeds (slice 5 plan §6.5) ----

    /**
     * The log segments on disk that a reader may read, oldest first: the run without a gap that ends at the one being
     * written. A segment below the first may be deleted at any moment by a flush, unless a pin keeps it.
     */
    public List<Long> logSegments() throws IOException {
        java.util.TreeSet<Long> present = new java.util.TreeSet<>();
        for (String name : io.list()) {
            long s = LogFormat.segmentNumber(name);
            if (s > 0) {
                present.add(s);
            }
        }
        long last = log.segment();
        List<Long> run = new ArrayList<>();
        for (long s = last; present.contains(s); s--) {
            run.add(s);
        }
        java.util.Collections.reverse(run);
        return run;
    }

    /**
     * The records of log segment {@code segment}, read from disk. The one being written is read up to the last record
     * whole on disk: everything forced is. Records a later segment replaced are left out.
     *
     * @throws FileNotFoundException if it has been deleted
     */
    public List<LogRecord> readLog(long segment) throws IOException {
        long current = log.segment();
        List<LogRecord> records = LogRecovery.read(io, config.log(), segment, segment >= current);
        long replaced = Long.MAX_VALUE;
        for (long s = segment + 1; s <= current; s++) {
            replaced = Math.min(replaced, firstIndex(s));
        }
        while (!records.isEmpty() && records.getLast().index() >= replaced) {
            records.removeLast();
        }
        return records;
    }

    private long firstIndex(long segment) throws IOException {
        Long known = firstIndexes.get(segment);
        if (known == null) {
            known = LogRecovery.firstIndex(io, segment);
            firstIndexes.put(segment, known);
        }
        return known;
    }

    // ---- index files (slice 4 plan §7.5) ----

    private static final String INDEX_PREFIX = "vix-";
    private static final String INDEX_SUFFIX = ".vxi";
    private static final int INDEX_DIGITS = 16;

    /** The name of index file {@code number}. */
    public static String indexFileName(long number) {
        if (number < 1) {
            throw new IllegalArgumentException("index file " + number);
        }
        String digits = Long.toString(number);
        return INDEX_PREFIX + "0".repeat(Math.max(0, INDEX_DIGITS - digits.length())) + digits + INDEX_SUFFIX;
    }

    /** The index file number in a file name, or -1. */
    static long indexFileNumber(String name) {
        if (!name.startsWith(INDEX_PREFIX) || !name.endsWith(INDEX_SUFFIX)
                || name.length() != INDEX_PREFIX.length() + INDEX_DIGITS + INDEX_SUFFIX.length()) {
            return -1;
        }
        try {
            return Long.parseLong(name.substring(INDEX_PREFIX.length(), INDEX_PREFIX.length() + INDEX_DIGITS));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The live index files, as the manifest names them. */
    public synchronized List<IndexFile> indexFiles() {
        return manifest.indexFiles();
    }

    /**
     * Writes {@code bytes} as a new index file, durably, and answers its number. Nothing names it yet: a crash before
     * {@link #switchIndexFile} leaves it for the next open to delete.
     */
    public long writeIndexFile(byte[] bytes) throws IOException {
        alive();
        long n;
        synchronized (this) {
            n = nextIndexFile++;
        }
        try {
            String name = indexFileName(n);
            try (dev.vexelray.knowledge.storage.io.AppendFile f = io.create(name)) {
                f.append(bytes);
                f.force();
            }
            io.syncDirectory();                   // the file's name is durable before a manifest names it
            return n;
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** Index file {@code number}, whole. */
    public byte[] readIndexFile(long number) throws IOException {
        return io.readAll(indexFileName(number));
    }

    /**
     * Makes {@code number} {@code key}'s index file, its catch-up starting in the log at {@code hold}, in one manifest
     * replacement; or, with {@code number} 0, forgets {@code key}'s file. The file it replaces is deleted, and so is
     * any log segment nothing needs any more.
     */
    public void switchIndexFile(String key, long number, LogPosition hold) throws IOException {
        alive();
        try {
            IndexFile old;
            synchronized (this) {
                alive();
                old = manifest.indexFile(key);
                Manifest next = manifest.withIndexFile(key, number == 0 ? null : new IndexFile(key, number, hold));
                next.write(io);
                manifest = next;
            }
            if (old != null && old.number() != number) {
                io.delete(indexFileName(old.number()));
            }
            deleteLogBefore(logFrom());
        } catch (IOException | RuntimeException e) {
            failed = true;
            throw e;
        }
    }

    /** The largest record the log takes. */
    public int maxRecordBytes() {
        return config.log().maxRecordBytes();
    }

    /** The segment the log is being written to: where a commit applied from now on will be. */
    public long logSegment() {
        return log.segment();
    }

    // ---- for tests and the shard ----

    /** Frozen memtables waiting for a flush. */
    public int frozenCount() {
        return view.frozen.size();
    }

    /** Every version the live segments hold, merged, in order. For tests. */
    List<Version> segmentContents() throws IOException {
        try (Held held = hold()) {
            List<Iterator<Version>> its = new ArrayList<>();
            for (Segment s : held.view.segments) {
                its.add(s.file.from(BEFORE_ALL));
            }
            List<Version> out = new ArrayList<>();
            new MergeIterator(its).forEachRemaining(out::add);
            return out;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** Live segments. */
    public int segmentCount() {
        return view.segments.size();
    }

    /** Data blocks read from the live segments since each was opened. */
    public long blocksRead() {
        return view.segments.stream().mapToLong(s -> s.file.blocksRead()).sum();
    }

    /** Versions in live segments. */
    public long segmentVersions() {
        return view.segments.stream().mapToLong(s -> s.file.count()).sum();
    }

    private void alive() throws IOException {
        if (failed) {
            throw new IOException("the version store has failed; reopen it to recover");
        }
    }

    /** Closes the log and the segments. Commits applied but not flushed are recovered from the log on the next open. */
    @Override
    public synchronized void close() throws IOException {
        failed = true;
        log.close();
        for (Segment s : view.segments) {
            s.file.close();
        }
        for (Segment s : obsolete) {
            s.file.close();
        }
    }
}
