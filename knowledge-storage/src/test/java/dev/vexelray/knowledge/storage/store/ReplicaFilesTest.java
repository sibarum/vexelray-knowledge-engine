package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogCrashTest;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.log.LogRecovery;
import dev.vexelray.knowledge.storage.log.LogWriter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.3, what a replica keeps on disk beside its log: the manifest's coverage by index and term with the
 * highest lease, the replicas it is one of, and its vote; and a store over a log with replaced records.
 */
final class ReplicaFilesTest {

    static CommitRecord commit(long txn, String value) {
        return new CommitRecord(txn, Timestamp.ofMicros(100 + txn), null,
                List.of(new CommitRecord.Write(20, new byte[] {(byte) txn}, value.getBytes())));
    }

    /** Commits 1 to 9, of which 5 on are replaced, across segments, with leases among them. */
    static FaultyFileIO replaced() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        var log = VersionStoreTest.SMALL.log();
        try (LogWriter w = LogWriter.open(io, log, LogRecovery.recover(io, log))) {
            w.term(1);
            w.append(LogFormat.LEASE, new LeaseRecord(Timestamp.ofMicros(5_000), 1).encode());
            for (int i = 1; i <= 9; i++) {
                w.appendCommit(commit(i, "old " + "x".repeat(60)));
            }
            w.replaceFrom(6);
            w.term(2);
            w.append(LogFormat.LEASE, new LeaseRecord(Timestamp.ofMicros(4_000), 2).encode());
            w.appendCommit(commit(5, "new"));
            w.force();
            assertEquals(8, w.nextIndex());
        }
        return io;
    }

    @Test
    void aStoreOverReplacedRecordsHoldsOnlyWhatStands() throws IOException {
        FaultyFileIO io = replaced();
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        check(store);
        List<Long> indexes = new ArrayList<>();
        for (long s : store.logSegments()) {
            for (LogRecord r : store.readLog(s)) {
                indexes.add(r.index());
            }
        }
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L), indexes, "read again segment by segment, without the replaced");

        // The lease outlives the log that held it.
        store.freeze();
        while (store.flushStep()) {
        }
        store.close();
        Covered c = Manifest.read(io).covered();
        assertEquals(7, c.index());
        assertEquals(2, c.term());
        assertEquals(Timestamp.ofMicros(5_000), c.lease());
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        check(store);
        store.close();
    }

    private static void check(VersionStore store) throws IOException {
        assertEquals(Timestamp.ofMicros(5_000), store.lease(), "the highest, not the last");
        for (int i = 1; i <= 9; i++) {
            byte[] v = store.get(20, new byte[] {(byte) i}, Timestamp.MAX);
            String found = v == null ? null : new String(v);
            if (i < 5) {
                assertTrue(found.startsWith("old "), i + ": " + found);
            } else if (i == 5) {
                assertEquals("new", found);
            } else {
                assertNull(found, "replaced: " + i);
            }
        }
    }

    @Test
    void commitsAreAppliedInTheOrderAppended() throws IOException {
        try (VersionStore store = VersionStore.open(new FaultyFileIO(), VersionStoreTest.SMALL)) {
            var first = store.append(commit(1, "a"));
            var second = store.append(commit(2, "b"));
            store.force();
            assertThrows(IllegalStateException.class, () -> store.apply(commit(2, "b"), second));
            store.apply(commit(1, "a"), first);
            store.apply(commit(2, "b"), second);
        }
    }

    @Test
    void aManifestAheadOfItsLogIsRefused() throws IOException {
        FaultyFileIO io = replaced();
        VersionStore.open(io, VersionStoreTest.SMALL).close();
        Manifest m = Manifest.read(io);
        long last = LogRecovery.recover(io, VersionStoreTest.SMALL.log()).records().getLast().position().segment();
        new Manifest(m.generation() + 1, new Covered(new dev.vexelray.knowledge.storage.log.LogPosition(last, 30), 99, 2,
                Timestamp.ZERO), m.segments(), m.indexFiles(), null).write(io);
        assertThrows(StoreCorruptedException.class, () -> VersionStore.open(io, VersionStoreTest.SMALL));
    }

    @Test
    void theManifestKeepsTheReplicas() throws IOException {
        FaultyFileIO io = replaced();
        VersionStore.open(io, VersionStoreTest.SMALL).close();
        UUID forming = new UUID(7, 8);
        Manifest one = Manifest.read(io).withReplicas(new Replicas(forming, List.of(2), 2));
        one.write(io);
        assertEquals(one, Manifest.read(io));
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        store.freeze();
        assertTrue(store.flushStep());
        store.close();
        assertEquals(one.replicas(), Manifest.read(io).replicas(), "a flush keeps them");

        Manifest three = Manifest.read(io).withReplicas(new Replicas(forming, List.of(1, 2, 5), 2));
        three.write(io);
        assertEquals(three, Manifest.read(io));
        StoreCorruptedException e = assertThrows(StoreCorruptedException.class,
                () -> VersionStore.open(io, VersionStoreTest.SMALL));
        assertTrue(e.getMessage().contains("replica 2 of [1, 2, 5]"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> three.write(io, 2), "format 2 cannot say it");
        assertThrows(IllegalArgumentException.class, () -> new Replicas(forming, List.of(1, 2), 3));
        assertThrows(IllegalArgumentException.class, () -> new Replicas(forming, List.of(2, 2), 2));
    }

    @Test
    void theVoteIsTheOldOneOrTheNewAfterACrash() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        assertEquals(Vote.NONE, Vote.read(io));
        Random r = new Random(3);
        Vote durable = Vote.NONE;
        int kept = 0;
        int lost = 0;
        for (int term = 1; term < 2_000; term++) {
            Vote next = new Vote(term, r.nextInt(4));
            io.crashAfter(1 + r.nextInt(8));
            try {
                next.write(io);
                durable = next;
            } catch (FaultyFileIO.CrashedException e) {
                assertTrue(io.crashed());
            }
            io.restart(LogCrashTest.survival(r));
            Vote found = Vote.read(io);
            assertTrue(found.equals(durable) || found.equals(next), found + ", not " + durable + " or " + next);
            kept += found.equals(next) ? 1 : 0;
            lost += found.equals(next) ? 0 : 1;
            durable = found;
        }
        assertTrue(kept > 100 && lost > 100, kept + " kept, " + lost + " lost");
    }

    @Test
    void aDamagedVoteIsNotNoVote() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        new Vote(4, 2).write(io);
        byte[] bytes = io.readAll(Vote.NAME);
        for (int i = 0; i < bytes.length; i++) {
            byte[] damaged = bytes.clone();
            damaged[i] ^= 0x10;
            io.delete(Vote.NAME);
            try (AppendFile f = io.create(Vote.NAME)) {
                f.append(damaged);
            }
            assertThrows(StoreCorruptedException.class, () -> Vote.read(io), "byte " + i);
        }
    }
}
