package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.LeaseRecord;
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 7 plan §6.3 and N-5, N-8: the store of one of several replicas shows nothing that it does not know to be
 * committed, hands its log on by index, and can be replaced by a copy of another's.
 */
final class HeldBackTest {

    static final UUID FORMING = new UUID(3, 9);

    static FaultyFileIO formed(int self) throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        VersionStore.open(io, VersionStoreTest.SMALL).close();
        VersionStore.form(io, new Replicas(FORMING, List.of(1, 2, 3), self));
        return io;
    }

    /** Appends commits {@code from} to {@code to}, each at the index of its number, in {@code term}. */
    static void append(VersionStore store, long from, long to, long term) throws IOException {
        for (long i = from; i <= to; i++) {
            store.append(i, term, LogFormat.COMMIT, ReplicaFilesTest.commit(i, "v" + i + " of " + term + "x".repeat(40))
                    .encode());
        }
        store.force();
    }

    static String get(VersionStore store, long i) throws IOException {
        byte[] v = store.get(20, new byte[] {(byte) i}, Timestamp.MAX);
        return v == null ? null : new String(v).replace("x", "");
    }

    /** A store with commits 1 to {@code n} applied and flushed. */
    static VersionStore flushed(FaultyFileIO io, int n) throws IOException {
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        store.append(1, 1, LogFormat.LEASE, new LeaseRecord(Timestamp.ofMicros(9_000), 1).encode());
        append(store, 2, n, 1);
        for (int to = 10; to < n + 10; to += 10) {
            store.applyUpTo(Math.min(to, n));
            store.freeze();
            while (store.flushStep()) {
            }
        }
        return store;
    }

    @Test
    void whatIsNotKnownCommittedIsHeldBackAndMayBeReplaced() throws IOException {
        FaultyFileIO io = formed(2);
        VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
        append(store, 1, 6, 1);
        store.append(7, 1, LogFormat.LEASE, new LeaseRecord(Timestamp.ofMicros(9_000), 1).encode());
        store.force();
        assertNull(get(store, 1));
        assertEquals(0, store.appliedIndex());
        assertEquals(Timestamp.ofMicros(9_000), store.highestLease());
        assertEquals(Timestamp.ZERO, store.lease());
        assertEquals(List.of(1L, 2L, 3L), store.applyUpTo(3).stream().map(LogRecord::index).toList());
        assertEquals("v3 of 1", get(store, 3));
        assertNull(get(store, 4));
        assertThrows(IllegalStateException.class, () -> VersionStore.open(io, VersionStoreTest.SMALL).replaceFrom(0, 2));
        store.close();

        // After a restart nothing is known committed but what is in the segments.
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertEquals(0, store.appliedIndex());
        assertEquals(7, store.lastIndex());
        assertEquals(List.of(), store.replayed());
        assertNull(get(store, 3));
        assertEquals(Timestamp.ofMicros(9_000), store.highestLease());
        store.applyUpTo(4);
        store.replaceFrom(5, 2);
        append(store, 5, 5, 2);
        store.applyUpTo(5);
        assertEquals("v5 of 2", get(store, 5));
        assertNull(get(store, 6));
        assertEquals(Timestamp.ZERO, store.highestLease(), "the replaced lease was never granted");
        store.freeze();
        while (store.flushStep()) {
        }
        store.close();
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertEquals(5, store.appliedIndex());
        assertEquals("v5 of 2", get(store, 5));
        store.close();
    }

    @Test
    void theLogIsReadByIndexAndKeptForTheOthers() throws IOException {
        FaultyFileIO io = formed(1);
        VersionStore store = flushed(io, 60);
        assertTrue(store.logSegments().size() > 5, "nothing goes while the others may need it");
        for (long from = 1; from <= 60; ) {
            List<LogRecord> some = store.readLog(from, 60, 200);
            assertFalse(some.isEmpty(), "at " + from);
            for (LogRecord r : some) {
                assertEquals(from++, r.index());
            }
        }
        assertEquals(1, store.readLog(17, 17, 1).size());
        assertEquals(List.of(), store.readLog(61, 70, 200));
        long keep = store.segmentOf(40);
        assertTrue(store.firstIndexOf(keep) <= 40);
        store.keepLogFrom(keep);
        store.append(61, 1, LogFormat.COMMIT, ReplicaFilesTest.commit(61, "last").encode());
        store.force();
        store.applyUpTo(61);
        store.freeze();
        while (store.flushStep()) {
        }
        assertEquals(keep, store.logSegments().getFirst());
        assertEquals(List.of(), store.readLog(1, 5, 200));
        assertEquals(40, store.readLog(40, 60, 1).getFirst().index());
        long first = store.firstIndexOf(keep);
        store.close();
        store = VersionStore.open(io, VersionStoreTest.SMALL);
        assertEquals(List.of(new VersionStore.Place(first, 1)), store.terms(), "though recovery read less");
        assertEquals(40, store.readLog(40, 60, 1).getFirst().index());
        store.close();
    }

    @Test
    void theTermsOfTheLogAreFoundThoughRecoveryDoesNotReadIt() throws IOException {
        for (long seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            FaultyFileIO io = formed(1);
            VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
            List<Long> terms = new ArrayList<>();
            long term = 1;
            while (terms.size() < 60) {
                if (r.nextInt(12) == 0) {
                    term += 1 + r.nextInt(2);
                    long from = store.appliedIndex() + 1 + r.nextInt((int) (terms.size() - store.appliedIndex()) + 1);
                    if (from <= terms.size()) {
                        store.replaceFrom(from, term);
                        terms.subList((int) from - 1, terms.size()).clear();
                    }
                }
                terms.add(term);
                append(store, terms.size(), terms.size(), term);
                if (r.nextInt(6) == 0) {
                    store.applyUpTo(store.appliedIndex() + r.nextInt((int) (terms.size() - store.appliedIndex()) + 1));
                    store.freeze();
                    while (store.flushStep()) {
                    }
                }
            }
            store.close();
            store = VersionStore.open(io, VersionStoreTest.SMALL);
            List<VersionStore.Place> expected = new ArrayList<>(List.of(new VersionStore.Place(0, 0)));
            for (int i = 0; i < terms.size(); i++) {
                if (terms.get(i) != expected.getLast().term()) {
                    expected.add(new VersionStore.Place(i + 1, terms.get(i)));
                }
            }
            assertEquals(expected, store.terms(), "seed " + seed);
            store.close();
        }
    }

    /** Copies {@code from}'s segments into {@code to}, a few bytes at a time, and finishes. */
    static void copy(VersionStore from, VersionStore to) throws IOException {
        try (VersionStore.CopyOut out = from.copyOut()) {
            VersionStore.CopyIn in = to.copyIn(out.index(), out.term(), out.lease(), out.sizes());
            while (!in.complete()) {
                in.write(out.read(in.file(), in.offset(), 97));
            }
            in.finish();
        }
    }

    @Test
    void aCopyTakesTheStoresPlaceWholeOrNotAtAllWhereverPowerFails() throws IOException {
        FaultyFileIO source = formed(1);
        VersionStore from = flushed(source, 60);
        int crashes = 0;
        for (int n = 1; ; n++) {
            FaultyFileIO io = formed(3);
            VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL);
            append(store, 1, 8, 1);
            store.applyUpTo(5);
            io.crashAfter(n);
            boolean done = false;
            try {
                copy(from, store);
                done = true;
                store.close();
            } catch (IOException e) {
                assertTrue(io.crashed(), "at " + n + ": " + e);
                crashes++;
            }
            boolean whole = !io.crashed();
            io.restart(FaultyFileIO.Survival.NOTHING_UNFORCED);
            for (int again = 0; again < 2; again++) {
                store = VersionStore.open(io, VersionStoreTest.SMALL);
                assertEquals(3, store.replicas().self(), "it stays the replica it was");
                if (store.appliedIndex() == 60) {
                    assertEquals(60, store.lastIndex());
                    assertEquals(List.of(new VersionStore.Place(60, 1)), store.terms());
                    assertEquals(Timestamp.ofMicros(9_000), store.lease(), "the lease comes with the copy");
                    for (int i = 2; i <= 60; i++) {
                        assertEquals("v" + i + " of 1", get(store, i));
                    }
                } else {
                    assertFalse(done, "a finished copy stays");
                    assertEquals(8, store.lastIndex(), "at " + n);
                    store.applyUpTo(8);
                    assertEquals("v8 of 1", get(store, 8));
                    assertNull(get(store, 9));
                }
                if (again == 0) {
                    store.close();
                }
            }
            if (store.appliedIndex() == 60) {
                append(store, 61, 63, 2);
                store.applyUpTo(63);
                assertEquals("v63 of 2", get(store, 63));
            }
            store.close();
            if (whole) {
                assertTrue(done);
                break;
            }
        }
        assertTrue(crashes > 10, crashes + " crashes");
        from.close();
    }

    @Test
    void aDamagedCopyIsRefusedAndChangesNothing() throws IOException {
        VersionStore from = flushed(formed(1), 60);
        int refused = 0;
        try (VersionStore.CopyOut out = from.copyOut()) {
            long all = out.sizes().stream().mapToLong(Long::longValue).sum();
            for (long bad = 0; bad < all; bad += 131) {
                FaultyFileIO io = formed(3);
                try (VersionStore store = VersionStore.open(io, VersionStoreTest.SMALL)) {
                    append(store, 1, 4, 1);
                    store.applyUpTo(4);
                    VersionStore.CopyIn in = store.copyIn(out.index(), out.term(), out.lease(), out.sizes());
                    long at = 0;
                    try {
                        while (!in.complete()) {
                            byte[] b = out.read(in.file(), in.offset(), 500);
                            if (bad >= at && bad < at + b.length) {
                                b = Arrays.copyOf(b, b.length);
                                b[(int) (bad - at)] ^= 4;
                            }
                            at += b.length;
                            in.write(b);
                        }
                        in.finish();
                    } catch (StoreCorruptedException e) {
                        refused++;
                        in.close();
                    }
                    assertEquals("v4 of 1", get(store, 4));
                    append(store, 5, 5, 1);
                    List<String> left = new ArrayList<>(io.list());
                    left.removeIf(f -> !f.endsWith(".vxs"));
                    assertEquals(List.of(), left, "nothing of it is left");
                }
            }
            assertTrue(refused == (all + 130) / 131, refused + " refused of " + (all + 130) / 131);
        }
        from.close();
    }
}
