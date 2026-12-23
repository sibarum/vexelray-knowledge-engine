package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.5 and §7.6, index files in the store: the manifest names them and the log position each holds; a
 * file written but never named, or replaced, is deleted; the log is kept from the oldest position held, by a file or
 * by the pin, and released when the hold moves on; a manifest of format 1 or 2 still reads.
 */
final class IndexFilesTest {

    long txn;

    void commits(VersionStore store, Random r, int n) throws IOException {
        for (int i = 0; i < n; i++, txn++) {
            CommitRecord c = Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn));
            VersionStoreTest.commit(store, List.of(c));
        }
    }

    static long oldestLog(FaultyFileIO io) throws IOException {
        long oldest = Long.MAX_VALUE;
        for (String name : io.list()) {
            long s = LogFormat.segmentNumber(name);
            if (s > 0) {
                oldest = Math.min(oldest, s);
            }
        }
        return oldest;
    }

    static void flushAll(VersionStore store) throws IOException {
        store.freeze();
        while (store.flushStep()) {
            // until every frozen memtable is written
        }
    }

    @Test
    void namedFilesSurviveAndOthersGo() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        long a = store.writeIndexFile(new byte[] {1, 2, 3});
        store.switchIndexFile("x", a, new LogPosition(store.logSegment(), 0));
        long stray = store.writeIndexFile(new byte[] {9});              // never named: a crash before the switch
        store.close();
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertEquals(List.of(new IndexFile("x", a, new LogPosition(1, 0))), store.indexFiles());
        assertArrayEquals(new byte[] {1, 2, 3}, store.readIndexFile(a));
        assertFalse(io.exists(VersionStore.indexFileName(stray)), "a file the manifest does not name");
        long b = store.writeIndexFile(new byte[] {4});
        assertTrue(b > stray, "numbers are not reused");
        store.switchIndexFile("x", b, new LogPosition(store.logSegment(), 0));
        assertFalse(io.exists(VersionStore.indexFileName(a)), "the replaced file");
        store.switchIndexFile("x", 0, null);
        assertEquals(List.of(), store.indexFiles());
        assertFalse(io.exists(VersionStore.indexFileName(b)), "a file forgotten");
        store.close();
    }

    @Test
    void theLogIsKeptFromTheOldestHold() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        Random r = new Random(5);
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        commits(store, r, 5);
        long held = store.logSegment();
        store.switchIndexFile("x", store.writeIndexFile(new byte[] {1}), new LogPosition(held, 0));
        long[] pin = {Long.MAX_VALUE};
        store.logPin(() -> pin[0]);
        commits(store, r, 60);                                          // many segments of 400 bytes
        flushAll(store);
        assertTrue(store.logSegment() > held + 3, "the log rolled");
        assertEquals(held, oldestLog(io), "kept from the file's hold");
        store.close();
        // Recovery reads from the hold, so the owner can catch up, and still applies only what segments lack.
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertEquals(held, store.recovered().first());
        long newer = store.logSegment();
        pin[0] = held + 1;
        store.logPin(() -> pin[0]);
        store.switchIndexFile("x", store.writeIndexFile(new byte[] {2}), new LogPosition(newer, 0));
        assertEquals(held + 1, oldestLog(io), "the pin keeps what the file no longer does");
        pin[0] = Long.MAX_VALUE;
        commits(store, r, 5);
        flushAll(store);
        assertEquals(Math.min(newer, store.logSegment()), oldestLog(io), "released");
        store.close();
    }

    @Test
    void aManifestOfAnOlderFormatStillReads() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        Random r = new Random(9);
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        commits(store, r, 20);
        flushAll(store);
        store.close();
        Manifest m = Manifest.read(io);
        assertTrue(m.indexFiles().isEmpty());
        for (int format = 1; format <= 2; format++) {
            m.write(io, format);
            Covered at = new Covered(m.covered().position(), 0, 0, dev.vexelray.knowledge.api.Timestamp.ZERO);
            assertEquals(m.covering(at), Manifest.read(io), "a position alone");
            store = VersionStore.open(io, VersionStoreTest.SMALL);
            assertEquals(List.of(), store.indexFiles());
            commits(store, r, 20);
            flushAll(store);
            store.close();
            m = Manifest.read(io);
            assertEquals(20L * (format + 1), m.covered().index(), "the index found from the log");
        }
    }

    @Test
    void aDamagedIndexFileIsTheOwnersProblem() throws IOException {
        // The store never reads an index file on open: one cut short opens, and its owner decides to rebuild.
        FaultyFileIO io = new FaultyFileIO();
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        long a = store.writeIndexFile(new byte[] {1, 2, 3, 4});
        store.switchIndexFile("x", a, new LogPosition(store.logSegment(), 0));
        store.close();
        io.delete(VersionStore.indexFileName(a));
        try (AppendFile f = io.create(VersionStore.indexFileName(a))) {
            f.append(new byte[] {1});
            f.force();
        }
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertArrayEquals(new byte[] {1}, store.readIndexFile(a));
        store.close();
    }
}
