package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.api.Timestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 1 plan §8.1: the version store against the {@link Model} through flushes, compactions with GC and reopens;
 * and GC keeping exactly the right versions around a horizon.
 */
final class VersionStoreTest {

    /** Tiny everything, so a short run flushes, rolls and compacts many times. */
    static final StoreConfig SMALL = new StoreConfig(new LogConfig(400, 1 << 16), 700, 64, 3, 2.0, 5);

    @TempDir
    Path dir;

    static void commit(VersionStore store, List<CommitRecord> batch) throws IOException {
        List<LogPosition> at = new ArrayList<>();
        for (CommitRecord c : batch) {
            at.add(store.append(c));
        }
        store.force();
        for (int i = 0; i < batch.size(); i++) {
            store.apply(batch.get(i), at.get(i));
        }
    }

    @Test
    void readsMatchTheModelThroughFlushesCompactionsAndReopens() throws IOException {
        for (boolean real : new boolean[] {false, true}) {
            Random r = new Random(111);
            for (int run = 0; run < (real ? 3 : 30); run++) {
                FileIO io = real ? new DirectoryFileIO(dir.resolve("run" + run)) : new FaultyFileIO();
                VersionStore store = VersionStore.open(io, SMALL);
                List<CommitRecord> commits = new ArrayList<>();
                Timestamp horizon = Timestamp.ZERO;
                long txn = 0;
                for (int step = 0; step < 300; step++) {
                    int action = r.nextInt(20);
                    if (action < 12) {
                        List<CommitRecord> batch = new ArrayList<>();
                        for (int i = 0; i < 1 + r.nextInt(3); i++, txn++) {
                            batch.add(Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn)));
                        }
                        commit(store, batch);
                        commits.addAll(batch);
                    } else if (action < 15) {
                        store.flushStep();
                    } else if (action < 17) {
                        horizon = rise(r, horizon, commits);
                        store.compactStep(horizon);
                    } else if (action == 17) {
                        horizon = rise(r, horizon, commits);
                        store.compactAll(horizon);
                    } else if (action == 18) {
                        store.freeze();
                    } else {
                        store.close();
                        store = VersionStore.open(io, SMALL);
                    }
                    check(r, store, commits, horizon);
                }
                assertTrue(store.segmentCount() > 0 || commits.isEmpty());
                store.close();
            }
        }
    }

    /** Moves the horizon up to a random committed timestamp, never down. */
    static Timestamp rise(Random r, Timestamp horizon, List<CommitRecord> commits) {
        if (commits.isEmpty()) {
            return horizon;
        }
        return Timestamp.max(horizon, commits.get(r.nextInt(commits.size())).commitTs());
    }

    /** Point reads and a whole-state scan at snapshots the horizon still allows. */
    static void check(Random r, VersionStore store, List<CommitRecord> commits, Timestamp horizon) throws IOException {
        Timestamp latest = commits.isEmpty() ? Timestamp.ZERO : commits.getLast().commitTs();
        List<Timestamp> snapshots = new ArrayList<>(List.of(Timestamp.MAX, latest, horizon));
        if (!commits.isEmpty()) {
            CommitRecord c = commits.get(r.nextInt(commits.size()));
            if (c.commitTs().compareTo(horizon) >= 0) {
                snapshots.add(c.commitTs());
                snapshots.add(new Timestamp(c.commitTs().wallMicros() + 5, 0));    // between commits
            }
        }
        Timestamp at = snapshots.get(r.nextInt(snapshots.size()));
        for (int q = 0; q < 5; q++) {
            int o = Model.OBJECTS[r.nextInt(3)];
            byte[] k = Model.KEYS.get(r.nextInt(Model.KEYS.size()));
            assertArrayEquals(Model.get(commits, o, k, at), store.get(o, k, at), o + ":" + Arrays.toString(k) + " at " + at);
        }
        assertEquals(Model.state(commits, at), Model.state(store, at), "state at " + at);
        for (int q = 0; q < 5; q++) {
            int o = Model.OBJECTS[r.nextInt(3)];
            byte[] k = Model.KEYS.get(r.nextInt(Model.KEYS.size()));
            // GC may drop a tombstone at or below the horizon, so only what is above one is certain.
            Timestamp since = Timestamp.max(at.equals(Timestamp.MAX) ? horizon : at, horizon);
            assertEquals(newestAfter(commits, o, k, null, since), store.newestTimestampAfter(o, k, since));
            byte[] to = Model.KEYS.get(r.nextInt(Model.KEYS.size()));
            if (Arrays.compareUnsigned(k, to) < 0) {
                assertEquals(newestAfter(commits, o, k, to, since), store.newestTimestampInAfter(o, k, to, since));
            }
        }
    }

    /** By brute force: the newest write after {@code since} of {@code from}, or of the range up to {@code to}. */
    static Timestamp newestAfter(List<CommitRecord> commits, int o, byte[] from, byte[] to, Timestamp since) {
        Timestamp newest = null;
        for (CommitRecord c : commits) {
            for (CommitRecord.Write w : c.writes()) {
                boolean in = to == null ? Arrays.equals(w.key(), from)
                        : Arrays.compareUnsigned(w.key(), from) >= 0 && Arrays.compareUnsigned(w.key(), to) < 0;
                if (w.objectId() == o && in && c.commitTs().isAfter(since)
                        && (newest == null || c.commitTs().isAfter(newest))) {
                    newest = c.commitTs();
                }
            }
        }
        return newest;
    }

    static void flushed(VersionStore store, long at, byte... keyAndValue) throws IOException {
        commit(store, List.of(new CommitRecord(at, Timestamp.ofMicros(at), null,
                List.of(new CommitRecord.Write(1, new byte[] {keyAndValue[0]}, new byte[] {keyAndValue[1]})))));
        store.freeze();
        store.flushStep();
    }

    /** Validation against a snapshot at or after everything flushed reads no file; against an older one, it does. */
    @Test
    void askingWhatChangedAfterARecentSnapshotReadsNoSegment() throws IOException {
        VersionStore store = VersionStore.open(new FaultyFileIO(), SMALL);
        flushed(store, 10, (byte) 1, (byte) 1);
        flushed(store, 20, (byte) 1, (byte) 2);
        long before = store.blocksRead();
        assertNull(store.newestTimestampAfter(1, new byte[] {1}, Timestamp.ofMicros(20)));
        assertNull(store.newestTimestampInAfter(1, new byte[0], null, Timestamp.ofMicros(20)));
        assertEquals(before, store.blocksRead());
        assertEquals(Timestamp.ofMicros(20), store.newestTimestampAfter(1, new byte[] {1}, Timestamp.ofMicros(19)));
        assertEquals(Timestamp.ofMicros(20), store.newestTimestampInAfter(1, new byte[0], null, Timestamp.ofMicros(19)));
        assertEquals(before + 2, store.blocksRead(), "the newer segment each time, and not the older");
    }

    /**
     * An index build writes its entries at its snapshot, below commits already flushed: a newer segment may hold the
     * older version.
     */
    @Test
    void aVersionAppliedLateDoesNotHideANewerOneInAnOlderSegment() throws IOException {
        VersionStore store = VersionStore.open(new FaultyFileIO(), SMALL);
        flushed(store, 20, (byte) 1, (byte) 2);
        flushed(store, 10, (byte) 1, (byte) 1);
        assertArrayEquals(new byte[] {2}, store.get(1, new byte[] {1}, Timestamp.MAX));
        assertArrayEquals(new byte[] {1}, store.get(1, new byte[] {1}, Timestamp.ofMicros(15)));
    }

    /** At any time after following began, the objects read the same at {@code asOf(S)} as at S, and never at less. */
    @Test
    void followedObjectsReadTheSameAsOfTheirLastChange() throws IOException {
        Random r = new Random(115);
        for (int run = 0; run < 30; run++) {
            FileIO io = new FaultyFileIO();
            VersionStore store = VersionStore.open(io, SMALL);
            Changes changes = store.follow(1, 2);
            assertEquals(Timestamp.ZERO, changes.asOf(Timestamp.MAX));
            List<CommitRecord> commits = new ArrayList<>();
            Timestamp began = Timestamp.ZERO;
            for (long txn = 0; txn < 150; txn++) {
                CommitRecord c = Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn));
                commit(store, List.of(c));
                commits.add(c);
                if (r.nextInt(10) == 0) {
                    store.flushStep();
                }
                if (r.nextInt(40) == 0) {
                    store.close();
                    store = VersionStore.open(io, SMALL);
                    changes = store.follow(1, 2);
                    began = changes.asOf(Timestamp.MAX);
                }
                Timestamp at = Timestamp.ofMicros(r.nextInt((int) (15 + 10 * txn)));
                Timestamp newest = null;
                for (CommitRecord x : commits) {
                    if (!x.commitTs().isAfter(at) && x.writes().stream().anyMatch(w -> w.objectId() != 3)) {
                        newest = x.commitTs();
                    }
                }
                newest = newest == null ? Timestamp.ZERO : newest;
                assertEquals(at.isBefore(began) ? null : newest, changes.asOf(at), "at " + at);
            }
            store.close();
        }
    }

    @Test
    void changesForgetTheOldestAndGiveUpOnOneOutOfOrder() {
        Changes c = new Changes(new int[] {1}, Timestamp.ofMicros(1));
        for (int i = 2; i <= Changes.KEPT + 10; i++) {
            c.note(Timestamp.ofMicros(i));
        }
        assertNull(c.asOf(Timestamp.ofMicros(10)));
        assertEquals(Timestamp.ofMicros(11), c.asOf(Timestamp.ofMicros(11)));
        c.note(Timestamp.ofMicros(500));
        assertNull(c.asOf(Timestamp.MAX), "a change below one noted: nothing can be said any more");
    }

    @Test
    void aScanStopsAtItsEndAndReadsAPrefixKeyBeforeItsChildren() throws IOException {
        VersionStore store = VersionStore.open(new FaultyFileIO(), SMALL);
        commit(store, List.of(new CommitRecord(1, Timestamp.ofMicros(10), null, List.of(
                new CommitRecord.Write(1, new byte[] {1}, new byte[] {10}),
                new CommitRecord.Write(1, new byte[] {1, 0}, new byte[] {11}),
                new CommitRecord.Write(1, new byte[] {2}, new byte[] {20}),
                new CommitRecord.Write(2, new byte[] {1}, new byte[] {99})))));
        store.freeze();
        store.flushStep();
        commit(store, List.of(new CommitRecord(2, Timestamp.ofMicros(20), null, List.of(
                new CommitRecord.Write(1, new byte[] {1}, new byte[] {12})))));
        List<String> seen = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(1, new byte[] {1}, new byte[] {2}, Timestamp.MAX)) {
            while (c.next()) {
                seen.add(Arrays.toString(c.key()) + "=" + Arrays.toString(c.value()) + "@" + c.ts());
            }
        }
        assertEquals(List.of("[1]=[12]@20.0", "[1, 0]=[11]@10.0"), seen);
        assertArrayEquals(new byte[] {10}, store.get(1, new byte[] {1}, Timestamp.ofMicros(15)));
        assertNull(store.get(1, new byte[] {1}, Timestamp.ofMicros(9)));
    }

    /**
     * After every version is in one compaction that reaches the oldest segment, exactly these remain per key: every
     * version above the horizon, and the newest at or below it unless that is a tombstone.
     */
    @Test
    void gcKeepsExactlyTheRightVersionsAroundTheHorizon() throws IOException {
        Random r = new Random(112);
        for (int run = 0; run < 50; run++) {
            VersionStore store = VersionStore.open(new FaultyFileIO(), SMALL);
            List<CommitRecord> commits = new ArrayList<>();
            for (long txn = 0; txn < 120; txn++) {
                CommitRecord c = Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn));
                commit(store, List.of(c));
                commits.add(c);
                if (r.nextInt(10) == 0) {
                    store.flushStep();
                }
            }
            store.freeze();
            while (store.flushStep()) {
                // flush everything
            }
            Timestamp horizon = commits.get(r.nextInt(commits.size())).commitTs();
            store.compactAll(horizon);

            Map<String, List<Version>> byKey = new HashMap<>();
            for (CommitRecord c : commits) {
                for (CommitRecord.Write w : c.writes()) {
                    byKey.computeIfAbsent(w.objectId() + ":" + Arrays.toString(w.key()), k -> new ArrayList<>())
                            .addFirst(new Version(w.objectId(), w.key(), c.commitTs(), w.value()));   // newest first
                }
            }
            List<Version> expected = new ArrayList<>();
            for (List<Version> versions : byKey.values()) {
                boolean keptOne = false;
                for (Version v : versions) {
                    if (v.ts().isAfter(horizon)) {
                        expected.add(v);
                    } else if (!keptOne) {
                        keptOne = true;
                        if (!v.isTombstone()) {
                            expected.add(v);
                        }
                    }
                }
            }
            expected.sort(Version.ORDER);
            assertEquals(expected, store.segmentContents(), "horizon " + horizon);
            store.close();
        }
    }

    /** A tombstone is kept when the run does not reach the oldest segment: an older value lies beneath it. */
    @Test
    void aTombstoneAboveOlderDataSurvivesAPartialCompaction() throws IOException {
        VersionStore store = VersionStore.open(new FaultyFileIO(), SMALL);
        byte[] k = {7};
        CommitRecord put = new CommitRecord(1, Timestamp.ofMicros(10), null, List.of(new CommitRecord.Write(1, k, new byte[] {1})));
        CommitRecord del = new CommitRecord(2, Timestamp.ofMicros(20), null, List.of(CommitRecord.Write.delete(1, k)));
        CommitRecord other = new CommitRecord(3, Timestamp.ofMicros(30), null,
                List.of(new CommitRecord.Write(1, new byte[] {8}, new byte[] {2})));
        for (CommitRecord c : List.of(put, del, other)) {
            commit(store, List.of(c));
            store.freeze();
            store.flushStep();
        }
        assertEquals(3, store.segmentCount());
        Timestamp horizon = Timestamp.ofMicros(30);
        store.compact(0, 2, horizon);                        // the two newest: the tombstone, not the put
        assertNull(store.get(1, k, horizon), "the put must not come back");
        assertEquals(2, store.segmentCount());
        store.compactAll(horizon);
        assertNull(store.get(1, k, horizon));
        assertEquals(1, store.segmentVersions(), "now the tombstone and the put are both gone");
    }

    @Test
    void flushingDeletesTheLogItCoversAndRecoverySkipsIt() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        VersionStore store = VersionStore.open(io, SMALL);
        Random r = new Random(113);
        List<CommitRecord> commits = new ArrayList<>();
        for (long txn = 0; txn < 200; txn++) {
            CommitRecord c = Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn));
            commit(store, List.of(c));
            commits.add(c);
        }
        long before = io.list().stream().filter(n -> LogFormat.segmentNumber(n) > 0).count();
        store.freeze();
        while (store.flushStep()) {
            // flush everything
        }
        long after = io.list().stream().filter(n -> LogFormat.segmentNumber(n) > 0).count();
        assertTrue(after < before && after <= 2, "log segments " + before + " -> " + after);
        store.close();
        VersionStore reopened = VersionStore.open(io, SMALL);
        assertEquals(Model.state(commits, Timestamp.MAX), Model.state(reopened, Timestamp.MAX));
        reopened.close();
    }

    @Test
    void openRefusesAManifestNamingAMissingSegment() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        VersionStore store = VersionStore.open(io, SMALL);
        commit(store, List.of(Model.commit(new Random(114), 0, Timestamp.ofMicros(10))));
        store.freeze();
        store.flushStep();
        store.close();
        String segment = io.list().stream().filter(n -> SegmentFile.number(n) > 0).findFirst().orElseThrow();
        io.delete(segment);
        assertThrows(StoreCorruptedException.class, () -> VersionStore.open(io, SMALL));
    }
}
