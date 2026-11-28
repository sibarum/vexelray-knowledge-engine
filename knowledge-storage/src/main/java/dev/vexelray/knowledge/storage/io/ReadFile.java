package dev.vexelray.knowledge.storage.io;

import java.io.Closeable;
import java.io.IOException;

/** A file open for positional reads. Safe for concurrent reads. */
public interface ReadFile extends Closeable {

    /**
     * Reads exactly {@code length} bytes at {@code position} into {@code into}.
     *
     * @throws java.io.EOFException if the file ends first
     */
    void read(long position, byte[] into, int offset, int length) throws IOException;

    long size() throws IOException;
}
