package dev.vexelray.knowledge.storage.io;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link FaultyFileIO} loses exactly what {@link FileIO}'s durability rules allow, as the test chooses. */
final class FaultyFileIOTest {

    /** Keeps {@code bytes} unforced bytes of every file and {@code changes} directory changes. */
    static FaultyFileIO.Survival keep(int changes, int bytes, boolean damage) {
        return new FaultyFileIO.Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return Math.min(changes, pending);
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

    @Test
    void unforcedBytesSurviveOnlyAsTheSurvivalChooses() throws IOException {
        for (int kept = 0; kept <= 3; kept++) {
            FaultyFileIO io = new FaultyFileIO();
            AppendFile f = io.create("log");
            io.syncDirectory();
            f.append(new byte[] {1, 2});
            f.force();
            f.append(new byte[] {3, 4, 5});
            io.restart(keep(0, kept, false));
            byte[] expected = java.util.Arrays.copyOf(new byte[] {1, 2, 3, 4, 5}, 2 + kept);
            assertArrayEquals(expected, io.readAll("log"), "kept " + kept);
        }
    }

    @Test
    void aTornWriteDamagesTheLastSurvivingByte() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        AppendFile f = io.create("log");
        io.syncDirectory();
        f.append(new byte[] {1, 2, 3});
        io.restart(keep(0, 2, true));
        assertArrayEquals(new byte[] {1, 2 ^ 0x5A}, io.readAll("log"));
    }

    @Test
    void forcedBytesAlwaysSurvive() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        AppendFile f = io.create("log");
        io.syncDirectory();
        f.append(new byte[] {1, 2, 3});
        f.force();
        io.restart(keep(0, 0, true));
        assertArrayEquals(new byte[] {1, 2, 3}, io.readAll("log"), "nothing unforced, so nothing to damage");
    }

    @Test
    void directoryChangesSurviveAsASyncedStateAndAPrefixOfTheRest() throws IOException {
        for (int kept = 0; kept <= 4; kept++) {
            FaultyFileIO io = new FaultyFileIO();
            io.create("synced").close();
            io.create("doomed").close();
            io.syncDirectory();
            io.create("a").close();                   // change 1
            io.rename("synced", "moved");             // change 2
            io.delete("doomed");                      // change 3
            io.create("b").close();                   // change 4
            io.restart(keep(kept, 0, false));
            List<List<String>> expected = List.of(
                    List.of("doomed", "synced"),
                    List.of("a", "doomed", "synced"),
                    List.of("a", "doomed", "moved"),
                    List.of("a", "moved"),
                    List.of("a", "b", "moved"));
            assertEquals(expected.get(kept), io.list(), "kept " + kept);
        }
    }

    @Test
    void aFileWhoseCreationWasLostLosesItsForcedBytesToo() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        AppendFile f = io.create("log");
        f.append(new byte[] {1});
        f.force();
        io.restart(keep(0, 0, false));
        assertEquals(List.of(), io.list(), "forcing a file does not make its name durable");
    }

    @Test
    void theChosenOperationCrashesAndSoDoesEverythingAfterUntilRestart() throws IOException {
        FaultyFileIO io = new FaultyFileIO();
        AppendFile f = io.create("log");
        io.crashAfter(2);                               // the second operation from here crashes
        f.append(new byte[] {1});                       // the first
        assertThrows(FaultyFileIO.CrashedException.class, f::force);
        assertTrue(io.crashed());
        assertThrows(FaultyFileIO.CrashedException.class, io::list);
        assertThrows(FaultyFileIO.CrashedException.class, () -> f.append(new byte[] {2}));
        io.restart(FaultyFileIO.Survival.EVERYTHING);
        assertArrayEquals(new byte[] {1}, io.readAll("log"));
        assertThrows(FaultyFileIO.CrashedException.class, () -> f.append(new byte[] {3}), "a handle from before");
    }
}
