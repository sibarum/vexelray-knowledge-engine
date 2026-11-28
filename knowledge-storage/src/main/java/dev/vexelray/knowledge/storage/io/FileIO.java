package dev.vexelray.knowledge.storage.io;

import java.io.IOException;
import java.util.List;

/**
 * The file system, as the storage engine uses it: one flat directory of named files (slice 1 plan §7.3). Everything
 * the engine writes goes through here, so crash tests can run on {@link FaultyFileIO}.
 *
 * <p><b>Durability</b>, as both implementations promise it and the engine relies on it:
 *
 * <ul>
 *   <li>Bytes appended to a file are durable once {@link AppendFile#force()} returns. Until then a crash may keep
 *       any prefix of them, damaged at its end.</li>
 *   <li>{@link #create}, {@link #rename} and {@link #delete} change the directory. They are durable once
 *       {@link #syncDirectory()} returns; until then a crash keeps some prefix of them, in order.</li>
 *   <li>{@link #truncate} is durable when it returns.</li>
 *   <li>{@link #rename} is atomic: after a crash the target is the old file or the new one, never a mix.</li>
 * </ul>
 *
 * Names are plain file names: no separators. After any {@link IOException} from a write, force or directory change,
 * the caller must assume nothing about what reached the disk and recover from it.
 */
public interface FileIO {

    /** Creates an empty file and opens it for appending. Fails if it exists. */
    AppendFile create(String name) throws IOException;

    /** Opens an existing file for appending at its end. */
    AppendFile openAppend(String name) throws IOException;

    /** Opens an existing file for positional reads. */
    ReadFile openRead(String name) throws IOException;

    /** The whole content of a file. */
    byte[] readAll(String name) throws IOException;

    /** The file's size in bytes. */
    long size(String name) throws IOException;

    /** Whether the file exists. */
    boolean exists(String name) throws IOException;

    /** The names of every file, sorted. */
    List<String> list() throws IOException;

    /** Deletes a file if it exists. */
    void delete(String name) throws IOException;

    /** Atomically renames {@code from} to {@code to}, replacing {@code to} if it exists. */
    void rename(String from, String to) throws IOException;

    /** Cuts a file to {@code size} bytes, durably. */
    void truncate(String name, long size) throws IOException;

    /** Makes every create, rename and delete so far durable. */
    void syncDirectory() throws IOException;

    /** Checks that {@code name} is a plain file name. */
    static String checkName(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) {
            throw new IllegalArgumentException("not a plain file name: " + name);
        }
        return name;
    }
}
