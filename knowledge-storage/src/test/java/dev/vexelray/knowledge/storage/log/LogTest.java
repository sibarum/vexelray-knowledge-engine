package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Frames;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 1 plan §8.1, the log: round trip, torn tail truncation, a corrupted middle record detected. */
final class LogTest {

    /** Small segments, so a few records fill one. */
    static final LogConfig SMALL = new LogConfig(400, 4096);

    @TempDir
    Path dir;

    FileIO io(String kind) throws IOException {
        return kind.equals("directory") ? new DirectoryFileIO(dir.resolve("log")) : new FaultyFileIO();
    }

    static List<CommitRecord> write(FileIO io, Random r, int n, long firstTxn) throws IOException {
        List<CommitRecord> written = new ArrayList<>();
        try (LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL))) {
            for (int i = 0; i < n; i++) {
                CommitRecord c = Commits.random(r, firstTxn + i);
                w.appendCommit(c);
                written.add(c);
                if (r.nextInt(3) == 0) {
                    w.force();
                }
            }
            w.force();
        }
        return written;
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "faulty"})
    void commitsRoundTripAcrossSegmentsAndRestarts(String kind) throws IOException {
        FileIO io = io(kind);
        Random r = new Random(91);
        List<CommitRecord> all = new ArrayList<>();
        for (int restart = 0; restart < 5; restart++) {
            all.addAll(write(io, r, 30, all.size()));
            LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
            assertEquals(all, rec.commits());
            for (int i = 1; i < rec.records().size(); i++) {
                assertTrue(rec.records().get(i - 1).position().compareTo(rec.records().get(i).position()) < 0);
            }
        }
        long segments = io.list().stream().filter(n -> LogFormat.segmentNumber(n) > 0).count();
        assertTrue(segments > 10, "small segments should have rolled often: " + segments);
        assertEquals(1, LogRecovery.recover(io, SMALL).first());
    }

    @Test
    void aTornTailIsDroppedAndCutOff() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        Random r = new Random(92);
        List<CommitRecord> forced = write(io, r, 3, 0);
        LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL));
        CommitRecord c1 = Commits.random(r, 3);
        CommitRecord c2 = Commits.random(r, 4);
        w.appendCommit(c1);
        w.force();
        w.appendCommit(c2);                              // never forced
        int c2Bytes = LogFormat.recordBytes(w.nextIndex() - 1, w.term(), c2.encode().length);
        io.restart(FaultyFileIO_keep(c2Bytes - 1, true));  // all but the last byte of c2 survives, damaged

        LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
        List<CommitRecord> expected = new ArrayList<>(forced);
        expected.add(c1);
        assertEquals(expected, rec.commits());
        assertEquals(LogRecovery.TailState.OPEN, rec.tail().state());
        assertTrue(rec.tail().size() > rec.tail().end(), "a torn tail is there");

        try (LogWriter again = LogWriter.open(io, SMALL, rec)) {
            String torn = LogFormat.segmentName(rec.tail().segment());
            assertTrue(io.size(torn) < rec.tail().size(), "cut off and sealed");
            CommitRecord c3 = Commits.random(r, 5);
            again.appendCommit(c3);
            again.force();
            expected.add(c3);
        }
        LogRecovery.Recovered after = LogRecovery.recover(io, SMALL);
        assertEquals(expected, after.commits());
    }

    @Test
    void garbageAfterTheLastRecordOnARealDiskIsATornTail() throws IOException {
        DirectoryFileIO io = new DirectoryFileIO(dir.resolve("log"));
        List<CommitRecord> written = write(io, new Random(93), 3, 0);
        String last = io.list().getLast();
        try (AppendFile f = io.openAppend(last)) {
            f.append(new byte[] {0x40, 1, 2, 3});         // a length, then not enough bytes
            f.force();
        }
        LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
        assertEquals(written, rec.commits());
        LogWriter.open(io, SMALL, rec).close();
        assertEquals(written, LogRecovery.recover(io, SMALL).commits());
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "faulty"})
    void aCorruptedRecordInASealedSegmentIsDetected(String kind) throws IOException {
        FileIO io = io(kind);
        write(io, new Random(94), 30, 0);
        String sealed = LogFormat.segmentName(2);
        byte[] bytes = io.readAll(sealed);
        bytes[LogFormat.HEADER_FRAME_BYTES + 8] ^= 0x01;     // inside the first record
        replace(io, sealed, bytes);
        LogCorruptedException e = assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL));
        assertTrue(e.getMessage().contains("segment 2"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "faulty"})
    void otherDamageIsDetected(String kind) throws IOException {
        FileIO io = io(kind);
        write(io, new Random(95), 30, 0);

        byte[] second = io.readAll(LogFormat.segmentName(2));
        io.delete(LogFormat.segmentName(2));
        assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL), "a missing segment");
        replace(io, LogFormat.segmentName(2), second);

        byte[] headerHit = second.clone();
        headerHit[3] ^= 0x01;
        replace(io, LogFormat.segmentName(2), headerHit);
        assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL), "a damaged header");

        replace(io, LogFormat.segmentName(2), Arrays.copyOf(second, second.length + 1));
        assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL), "a byte after the seal");

        replace(io, LogFormat.segmentName(2), second);
        String last = io.list().getLast();
        byte[] lastBytes = io.readAll(last);
        lastBytes[LogFormat.HEADER_FRAME_BYTES + 8] ^= 0x01;
        replace(io, last, lastBytes);
        LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
        assertEquals(LogRecovery.TailState.OPEN, rec.tail().state(), "in the last segment, damage is a torn tail");
    }

    @Test
    void aRecordOfAnUnknownTypeIsRefused() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        ByteWriter out = new ByteWriter();
        Frames.write(out, LogFormat.HEADER, LogFormat.header(1, 1));
        Frames.write(out, 99, new byte[] {1});
        replace(io, LogFormat.segmentName(1), out.toByteArray());
        LogCorruptedException e = assertThrows(LogCorruptedException.class, () -> LogRecovery.recover(io, SMALL));
        assertTrue(e.getMessage().contains("unknown type 99"), e.getMessage());
    }

    @Test
    void aSegmentWhoseHeaderNeverLandedIsReplaced() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        List<CommitRecord> written = write(io, new Random(96), 3, 0);
        LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL)).close();   // seals the last, begins an empty one
        long next = LogRecovery.recover(io, SMALL).tail().segment();
        byte[] header = io.readAll(LogFormat.segmentName(next));
        replace(io, LogFormat.segmentName(next), Arrays.copyOf(header, 7));   // as if its header was torn
        LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
        assertEquals(LogRecovery.TailState.HEADERLESS, rec.tail().state());
        assertEquals(written, rec.commits());
        try (LogWriter w = LogWriter.open(io, SMALL, rec)) {
            assertEquals(next, w.segment(), "the number is reused");
        }
        assertEquals(LogRecovery.TailState.OPEN, LogRecovery.recover(io, SMALL).tail().state());
    }

    @Test
    void aWriterThatFailedRefusesEverything() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL));
        io.crashAfter(1);
        assertThrows(IOException.class, () -> w.appendCommit(Commits.random(new Random(97), 0)));
        io.restart(FaultyFileIO.Survival.EVERYTHING);
        assertThrows(IOException.class, w::force, "failed for good, even after the disk is back");
    }

    @Test
    void commitRecordsRoundTripAndRefuseMalformedBytes() {
        Random r = new Random(98);
        for (int i = 0; i < 5_000; i++) {
            CommitRecord c = Commits.random(r, r.nextLong(1L << 40));
            assertEquals(c, CommitRecord.decode(c.encode()));
        }
        CommitRecord none = new CommitRecord(1, dev.vexelray.knowledge.api.Timestamp.ZERO, null,
                List.of(CommitRecord.Write.delete(3, new byte[] {1})));
        CommitRecord back = CommitRecord.decode(none.encode());
        assertNull(back.idempotencyKey());
        assertTrue(back.writes().getFirst().isTombstone());
        byte[] bytes = Commits.random(r, 7).encode();
        assertThrows(MalformedException.class, () -> CommitRecord.decode(Arrays.copyOf(bytes, bytes.length + 1)));
        for (int cut = 0; cut < bytes.length; cut++) {
            byte[] part = Arrays.copyOf(bytes, cut);
            assertThrows(MalformedException.class, () -> CommitRecord.decode(part), "cut at " + cut);
        }
    }

    @Test
    void segmentNames() {
        assertEquals("log-0000000000000001.wal", LogFormat.segmentName(1));
        assertEquals(42, LogFormat.segmentNumber(LogFormat.segmentName(42)));
        assertEquals(-1, LogFormat.segmentNumber("log-000000000000000x.wal"));
        assertEquals(-1, LogFormat.segmentNumber("MANIFEST"));
        assertEquals(-1, LogFormat.segmentNumber("log-0000000000000000.wal"));
    }

    static void replace(FileIO io, String name, byte[] bytes) throws IOException {
        io.delete(name);
        try (AppendFile f = io.create(name)) {
            f.append(bytes);
            f.force();
        }
        io.syncDirectory();
    }

    static FaultyFileIO.Survival FaultyFileIO_keep(int bytes, boolean damage) {
        return new FaultyFileIO.Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return pending;
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return Math.min(bytes, unforced);
            }

            @Override
            public boolean damaged(String name) {
                return damage;
            }
        };
    }
}
