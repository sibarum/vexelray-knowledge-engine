package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.time.Timestamp;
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
import static org.junit.jupiter.api.Assertions.assertThrows;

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
                assertEquals(versions.size(), SegmentFile.write(io, n, versions.iterator(), 1 + r.nextInt(200)));
                SegmentFile s = SegmentFile.open(io, n);
                assertEquals(versions, drain(s.from(BEFORE_ALL)));
                for (int q = 0; q < 50; q++) {
                    Version from = Version.seek(r.nextInt(5), Model.KEYS.get(r.nextInt(Model.KEYS.size())),
                            new Timestamp(r.nextInt(52), r.nextInt(2)));
                    List<Version> expected = versions.stream().filter(v -> Version.ORDER.compare(v, from) >= 0).toList();
                    assertEquals(expected, drain(s.from(from)), "from " + from);
                }
                s.close();
            }
        }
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
