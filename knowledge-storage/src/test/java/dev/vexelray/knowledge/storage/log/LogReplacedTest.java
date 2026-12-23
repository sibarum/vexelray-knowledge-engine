package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan N-5 and §6.3, log format 2: records carry their index and term; records a new leader has others for are
 * replaced, across segments and restarts, and with a crash at every write; and format 1 still reads.
 */
final class LogReplacedTest {

    static final LogConfig SMALL = new LogConfig(300, 4096);

    /** A record as written: its term, type and bytes. Its index is its place in the list, from 1. */
    record Written(long term, int type, List<Byte> payload) {
        static Written of(long term, int type, byte[] payload) {
            List<Byte> b = new ArrayList<>();
            for (byte x : payload) {
                b.add(x);
            }
            return new Written(term, type, b);
        }
    }

    /** One replica's log and what it should hold. */
    static final class Replica {
        final Random r;
        final FaultyFileIO io = new FaultyFileIO();
        /** All that was appended and not replaced. */
        List<Written> now = new ArrayList<>();
        /** How much of {@link #now} is durable. */
        int durable;
        /** Where a replacement under way began, or 0. */
        int replacing;
        long term;
        long txn;
        int replacements;
        LogWriter w;

        Replica(long seed) {
            r = new Random(seed);
        }

        void open() throws IOException {
            w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL));
        }

        void step() throws IOException {
            int action = r.nextInt(12);
            if (action < 8) {
                boolean lease = r.nextInt(4) == 0;
                byte[] payload = lease ? new LeaseRecord(Timestamp.ofMicros(1 + r.nextInt(1000)), 1 + r.nextInt(3)).encode()
                        : Commits.random(r, txn++).encode();
                int type = lease ? LogFormat.LEASE : LogFormat.COMMIT;
                now.add(Written.of(w.term(), type, payload));
                assertEquals(now.size(), w.nextIndex());
                w.append(type, payload);
            } else if (action < 11) {
                w.force();
                durable = now.size();
            } else {
                replacing = 1 + r.nextInt(now.size() + 1);
                // The new leader's records may be of any term from the last one that stands.
                long floor = replacing == 1 ? 0 : now.get(replacing - 2).term();
                long next = replacing <= now.size() ? floor + r.nextInt((int) (term - floor) + 2) : term + 1;
                w.replaceFrom(replacing, next);
                if (replacing <= now.size()) {
                    replacements++;
                    durable = replacing - 1;                  // durable by itself, with all that stands
                }
                now = new ArrayList<>(now.subList(0, replacing - 1));
                replacing = 0;
                term = next;
            }
        }

        /** Checks what a restart finds, and goes on from it. */
        void recovered() throws IOException {
            LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
            List<Written> found = new ArrayList<>();
            LogPosition last = null;
            for (LogRecord x : rec.records()) {
                assertEquals(found.size() + 1, x.index(), "an index");
                assertTrue(last == null || last.compareTo(x.position()) < 0, "positions rise with indexes");
                last = x.position();
                found.add(Written.of(x.term(), x.type(), x.payload()));
            }
            assertEquals(found.size() + 1, rec.nextIndex());
            boolean replaced = replacing > 0 && found.equals(now.subList(0, Math.min(now.size(), replacing - 1)));
            if (!replaced) {
                assertTrue(found.size() >= durable, "lost what was durable: " + found.size() + " of " + durable);
                assertEquals(now.subList(0, Math.min(now.size(), found.size())), found, "not what was written");
            }
            now = found;
            durable = found.size();
            replacing = 0;
            term = rec.lastTerm();
        }
    }

    @Test
    void replacedRecordsAreGoneAcrossSegmentsAndRestarts() throws IOException {
        int replacements = 0;
        long segments = 0;
        for (long seed = 0; seed < 200; seed++) {
            Replica x = new Replica(seed);
            for (int restart = 0; restart < 4; restart++) {
                x.open();
                for (int i = 0; i < 60; i++) {
                    x.step();
                }
                x.w.force();
                x.durable = x.now.size();
                x.w.close();
                x.recovered();
            }
            replacements += x.replacements;
            segments += LogRecovery.recover(x.io, SMALL).tail().segment();
        }
        assertTrue(replacements > 1_000 && segments > 5_000, replacements + " replacements, " + segments + " segments");
    }

    @Test
    void aCrashAtEveryWriteLeavesWhatWasDurable() throws IOException {
        int crashes = 0;
        int inReplacing = 0;
        for (long seed = 0; seed < 60; seed++) {
            for (int at = 1; ; at++) {
                Replica x = new Replica(seed);
                x.io.crashAfter(at);
                try {
                    x.open();
                    for (int i = 0; i < 40; i++) {
                        x.step();
                    }
                    break;                                   // past the last write: every one has been crashed at
                } catch (FaultyFileIO.CrashedException e) {
                    crashes++;
                    inReplacing += x.replacing > 0 ? 1 : 0;
                }
                Random survives = new Random(seed * 1_000 + at);
                x.io.restart(LogCrashTest.survival(survives));
                try {
                    x.recovered();
                    x.open();                                 // and the log goes on from there
                    for (int i = 0; i < 10; i++) {
                        x.step();
                    }
                    x.w.force();
                    x.durable = x.now.size();
                    x.recovered();
                } catch (AssertionError | IOException e) {
                    throw new AssertionError("seed " + seed + ", crash at " + at + ": " + e.getMessage(), e);
                }
            }
        }
        assertTrue(crashes > 3_000 && inReplacing > 200, crashes + " crashes, " + inReplacing + " while replacing");
    }

    // ---- format 1 ----

    /** Segment {@code n} as builds before slice 7 wrote it. */
    static byte[] formatOne(long n, List<CommitRecord> commits, boolean sealed) {
        ByteWriter header = new ByteWriter();
        header.writeBytes(LogFormat.MAGIC);
        Varint.write(header, 1);
        header.writeLong(n);
        ByteWriter out = new ByteWriter();
        Frames.write(out, LogFormat.HEADER, header.toByteArray());
        for (CommitRecord c : commits) {
            Frames.write(out, LogFormat.COMMIT, c.encode());
        }
        if (sealed) {
            Frames.write(out, LogFormat.SEAL, LogFormat.seal(n, commits.size()));
        }
        return out.toByteArray();
    }

    @Test
    void formatOneReadsAndIsGoneOnFrom() throws IOException {
        Random r = new Random(5);
        List<CommitRecord> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(Commits.random(r, i));
        }
        FaultyFileIO io = new FaultyFileIO();
        LogTest.replace(io, LogFormat.segmentName(3), formatOne(3, all.subList(0, 5), true));
        LogTest.replace(io, LogFormat.segmentName(4), formatOne(4, all.subList(5, 9), true));
        LogTest.replace(io, LogFormat.segmentName(5), formatOne(5, all.subList(9, 12), false));
        LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL, 3);
        assertEquals(all, rec.commits());
        assertEquals(13, rec.nextIndex());
        try (LogWriter w = LogWriter.open(io, SMALL, rec)) {
            w.term(4);
            w.append(LogFormat.LEASE, new LeaseRecord(Timestamp.ofMicros(9), 1).encode());
            w.force();
        }
        // A record keeps its index whichever segment the log is read from.
        for (long from = 3; from <= 6; from++) {
            rec = LogRecovery.recover(io, SMALL, from);
            assertEquals(14, rec.nextIndex());
            for (int i = 0; i < rec.records().size(); i++) {
                assertEquals(14 - rec.records().size() + i, rec.records().get(i).index());
            }
            assertEquals(4, rec.lastTerm());
            assertEquals(0, from == 6 ? 0 : rec.records().getFirst().term());
        }
        assertEquals(Long.MAX_VALUE, LogRecovery.firstIndex(io, 4));
        assertEquals(13, LogRecovery.firstIndex(io, 6));
    }

    @Test
    void whatCannotFollowIsRefused() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        try (LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL))) {
            w.term(3);
            w.appendCommit(Commits.random(new Random(1), 1));
            w.force();
            assertThrows(IllegalArgumentException.class, () -> w.term(2), "a term falls");
            assertThrows(IllegalArgumentException.class, () -> w.replaceFrom(3, 3), "a gap");
            assertThrows(IllegalArgumentException.class, () -> w.replaceFrom(0, 3));
        }
        LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL)).close();        // seals 1, begins 2 at index 2

        refused(io, 2, LogFormat.header(2, 3), 3, 3, "a segment after a gap");
        refused(io, 2, LogFormat.header(2, 2), 3, 3, "a record that is not next");
        refused(io, 2, LogFormat.header(2, 2), 2, 2, "a term that falls");
        LogTest.replace(io, LogFormat.segmentName(2), formatOne(2, List.of(), false));
        assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL), "format 1 after format 2");
    }

    private static void refused(FaultyFileIO io, long segment, byte[] header, long index, long term, String why)
            throws IOException {
        ByteWriter out = new ByteWriter();
        Frames.write(out, LogFormat.HEADER, header);
        Frames.write(out, LogFormat.COMMIT,
                LogFormat.record(index, term, Commits.random(new Random(2), 2).encode()));
        LogTest.replace(io, LogFormat.segmentName(segment), out.toByteArray());
        assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL), why);
    }
}
