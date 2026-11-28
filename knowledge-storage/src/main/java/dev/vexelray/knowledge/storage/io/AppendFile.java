package dev.vexelray.knowledge.storage.io;

import java.io.Closeable;
import java.io.IOException;

/** A file open for appending. One writer at a time. */
public interface AppendFile extends Closeable {

    /** Appends bytes at the end. Not durable until {@link #force()}. */
    void append(byte[] bytes, int offset, int length) throws IOException;

    default void append(byte[] bytes) throws IOException {
        append(bytes, 0, bytes.length);
    }

    /** Makes everything appended so far durable. */
    void force() throws IOException;

    /** The file's size, including bytes not yet forced. */
    long size() throws IOException;
}
