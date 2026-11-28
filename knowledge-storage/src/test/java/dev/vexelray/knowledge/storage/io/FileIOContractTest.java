package dev.vexelray.knowledge.storage.io;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What both {@link FileIO}s do while nothing crashes. */
final class FileIOContractTest {

    @TempDir
    Path dir;

    FileIO io(String kind) throws IOException {
        return kind.equals("directory") ? new DirectoryFileIO(dir.resolve("files")) : new FaultyFileIO();
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "faulty"})
    void appendsReadBackWholeAndByPosition(String kind) throws IOException {
        FileIO io = io(kind);
        try (AppendFile f = io.create("a")) {
            f.append(new byte[] {1, 2, 3});
            f.append(new byte[] {9, 4, 5, 9}, 1, 2);
            f.force();
            assertEquals(5, f.size());
        }
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5}, io.readAll("a"));
        try (AppendFile f = io.openAppend("a")) {
            f.append(new byte[] {6});
            f.force();
        }
        assertEquals(6, io.size("a"));
        try (ReadFile r = io.openRead("a")) {
            byte[] into = new byte[3];
            r.read(2, into, 0, 3);
            assertArrayEquals(new byte[] {3, 4, 5}, into);
            assertThrows(EOFException.class, () -> r.read(4, new byte[3], 0, 3));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"directory", "faulty"})
    void namesCanBeCreatedOnceRenamedOverAndDeleted(String kind) throws IOException {
        FileIO io = io(kind);
        io.create("b").close();
        try (AppendFile f = io.create("a")) {
            f.append(new byte[] {7});
            f.force();
        }
        assertThrows(FileAlreadyExistsException.class, () -> io.create("a"));
        assertEquals(List.of("a", "b"), io.list());
        io.rename("a", "b");
        assertEquals(List.of("b"), io.list());
        assertArrayEquals(new byte[] {7}, io.readAll("b"));
        assertFalse(io.exists("a"));
        io.truncate("b", 0);
        assertEquals(0, io.size("b"));
        io.delete("b");
        io.delete("b");
        io.syncDirectory();
        assertTrue(io.list().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> io.create("../x"));
        assertThrows(IllegalArgumentException.class, () -> io.create("a/b"));
    }
}
