package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.api.Timestamp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Segments: round trips, seeks from anywhere, damage detected; and the merge iterator. */
final class SegmentFileTest {

    static final Version BEFORE_ALL = Version.seek(-1, new byte[0], Timestamp.MAX);

    @TempDir
    Path dir;

    static List<Version> randomSorted(Random r, int n) {
        TreeSet<Version> set = new TreeSet<>(Version.ORDER);
        while (set.size() < n) {
            byte[] key = Model.KEYS.get(r.nextInt(Model.KEYS.size()));
            byte[] value = r.nextInt(4) == 0 ? null : new byte[r.nextInt(40)];
            if (value != null) {
                r.nextBytes(value);
            }
            set.add(new Version(Model.OBJECTS[r.nextInt(3)], key, new Timestamp(1 + r.nextInt(50), r.nextInt(2)), value));
        }
        return new ArrayList<>(set);
    }

    static List<Version> drain(Iterator<Version> it) {
        List<Version> out = new ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    @Test
    void versionsRoundTripAndSeekFromAnywhere() throws IOException {
        Random r = new Random(101);
        for (FileIO io : List.of(new FaultyFileIO(), new DirectoryFileIO(dir.resolve("s")))) {
            for (int run = 0; run < 40; run++) {
                List<Version> versions = randomSorted(r, 1 + r.nextInt(300));
                long n = run + 1;
                int format = 1 + r.nextInt(SegmentFile.FORMAT_VERSION);
                assertEquals(versions.size(), SegmentFile.write(io, n, versions.iterator(), 1 + r.nextInt(200), format));
                SegmentFile s = SegmentFile.open(io, n);
                assertEquals(format == 1 ? Timestamp.MAX
                        : versions.stream().map(Version::ts).max(Timestamp::compareTo).orElseThrow(), s.newest());
                assertEquals(versions, drain(s.from(BEFORE_ALL)));
                for (int q = 0; q < 50; q++) {
                    Version from = Version.seek(r.nextInt(5), Model.KEYS.get(r.nextInt(Model.KEYS.size())),
                            new Timestamp(r.nextInt(52), r.nextInt(2)));
                    List<Version> expected = versions.stream().filter(v -> Version.ORDER.compare(v, from) >= 0).toList();
                    assertEquals(expected, drain(s.from(from)), "from " + from);
                    assertEquals(expected.stream().filter(v -> v.sameKey(from)).findFirst().orElse(null),
                            s.version(from.objectId(), from.key(), from.ts()), "the version at " + from);
                }
                s.close();
            }
        }
    }

    /** A key's versions may fill many blocks, with others' before and after: each is found, from the block it is in. */
    @Test
    void aVersionIsFoundInWhicheverBlockItIs() throws IOException {
        for (int format = 1; format <= SegmentFile.FORMAT_VERSION; format++) {
            FaultyFileIO io = new FaultyFileIO();
            List<Version> versions = new ArrayList<>();
            for (byte k = 1; k <= 3; k++) {
                for (int t = 60; t > 0; t -= 2) {
                    versions.add(new Version(1, new byte[] {k}, Timestamp.ofMicros(t), new byte[] {k, (byte) t}));
                }
            }
            SegmentFile.write(io, 1, versions.iterator(), 90, format);
            SegmentFile s = SegmentFile.open(io, 1);
            for (byte k = 0; k <= 4; k++) {
                for (int t = 0; t <= 62; t++) {
                    Version v = s.version(1, new byte[] {k}, Timestamp.ofMicros(t));
                    int at = Math.min(60, t / 2 * 2);
                    if (k == 0 || k == 4 || at == 0) {
                        assertNull(v);
                    } else {
                        assertEquals(new Version(1, new byte[] {k}, Timestamp.ofMicros(at), new byte[] {k, (byte) at}), v);
                    }
                }
            }
        }
    }

    /** A present key reads one block; an absent one hardly ever reads any. */
    @Test
    void pointReadsOfAbsentKeysReadAlmostNoBlocks() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        List<Version> versions = new ArrayList<>();
        int n = 20_000;
        for (int i = 0; i < n; i++) {
            versions.add(new Version(1, key(2 * i), Timestamp.ofMicros(5), new byte[20]));
        }
        SegmentFile.write(io, 1, versions.iterator(), 4_096);
        SegmentFile s = SegmentFile.open(io, 1);
        for (int i = 0; i < n; i++) {
            assertNull(s.version(1, key(2 * i + 1), Timestamp.MAX));
        }
        assertTrue(s.blocksRead() < n / 50, s.blocksRead() + " blocks read for " + n + " absent keys");
        long before = s.blocksRead();
        for (int i = 0; i < n; i += 100) {
            assertEquals(versions.get(i), s.version(1, key(2 * i), Timestamp.MAX));
        }
        assertEquals(n / 100, s.blocksRead() - before);
    }

    private static byte[] key(int i) {
        return new byte[] {(byte) (i >>> 24), (byte) (i >>> 16), (byte) (i >>> 8), (byte) i};
    }

    /** The filter is stored: what it computes may not change without a new segment format. */
    @Test
    void theFilterIsStable() {
        long[] hashes = new long[3];
        for (int i = 0; i < 3; i++) {
            hashes[i] = BlockFilter.hash(7 + i, key(1_000 * i));
        }
        assertEquals("d00c1c028131802c", java.util.HexFormat.of().formatHex(BlockFilter.of(hashes, 3)));
    }

    @Test
    void anEmptySegmentRoundTrips() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        assertEquals(0, SegmentFile.write(io, 1, List.<Version>of().iterator(), 64));
        assertEquals(List.of(), drain(SegmentFile.open(io, 1).from(BEFORE_ALL)));
    }

    @Test
    void everyDamagedByteIsDetected() throws IOException {
        Random r = new Random(102);
        FaultyFileIO io = new FaultyFileIO();
        List<Version> versions = randomSorted(r, 40);
        SegmentFile.write(io, 1, versions.iterator(), 128);
        byte[] good = io.readAll(SegmentFile.name(1));
        for (int at = 0; at < good.length; at++) {
            byte[] bad = good.clone();
            bad[at] ^= (byte) (1 << r.nextInt(8));
            io.delete(SegmentFile.name(1));
            try (AppendFile f = io.create(SegmentFile.name(1))) {
                f.append(bad);
            }
            try {
                SegmentFile s = SegmentFile.open(io, 1);
                UncheckedIOException e = assertThrows(UncheckedIOException.class, () -> drain(s.from(BEFORE_ALL)),
                        "byte " + at + " of " + good.length);
                assertInstanceOf(StoreCorruptedException.class, e.getCause());
            } catch (StoreCorruptedException expected) {
                // caught on open: the trailer or the index
            }
        }
    }

    @Test
    void theMergeTakesTheNewestSourceOfADuplicate() {
        Random r = new Random(103);
        for (int run = 0; run < 500; run++) {
            List<List<Version>> sources = new ArrayList<>();
            TreeSet<Version> union = new TreeSet<>(Version.ORDER);
            for (int s = 0; s < 1 + r.nextInt(5); s++) {
                List<Version> vs = randomSorted(r, r.nextInt(30));
                sources.add(vs);
                for (Version v : vs) {
                    if (!union.contains(v)) {
                        union.add(v);                       // the first source to hold it is the newest
                    }
                }
            }
            List<Iterator<Version>> its = sources.stream().map(List::iterator).toList();
            assertEquals(new ArrayList<>(union), drain(new MergeIterator(its)));
        }
    }

    @Test
    void aParentKeysVersionsComeBeforeItsChildren() {
        List<Version> sorted = new ArrayList<>(List.of(
                new Version(1, new byte[] {1, 0}, new Timestamp(9, 0), null),
                new Version(1, new byte[] {1}, new Timestamp(1, 0), null),
                new Version(1, new byte[] {1}, new Timestamp(5, 0), null),
                new Version(1, new byte[] {1, 0}, new Timestamp(2, 0), null)));
        sorted.sort(Version.ORDER);
        assertEquals(List.of("[1]@5.0", "[1]@1.0", "[1, 0]@9.0", "[1, 0]@2.0"),
                sorted.stream().map(v -> java.util.Arrays.toString(v.key()) + "@" + v.ts()).toList());
    }
}
