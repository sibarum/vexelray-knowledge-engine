package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.io.ReadFile;

import java.io.IOException;
import java.util.List;

/** Files in memory on a disk whose forces take as long as a test says. */
final class SlowFiles implements FileIO {

    private final FaultyFileIO io = new FaultyFileIO();
    /** What each force of a file takes, in milliseconds. */
    volatile long forceMillis;

    private AppendFile slow(AppendFile f) {
        return new AppendFile() {
            @Override
            public void append(byte[] bytes, int offset, int length) throws IOException {
                f.append(bytes, offset, length);
            }

            @Override
            public void force() throws IOException {
                try {
                    // In steps, so that a disk that is quick again ends a force under way.
                    for (long began = System.nanoTime(); System.nanoTime() - began < forceMillis * 1_000_000; ) {
                        Thread.sleep(1);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                f.force();
            }

            @Override
            public long size() throws IOException {
                return f.size();
            }

            @Override
            public void close() throws IOException {
                f.close();
            }
        };
    }

    @Override
    public AppendFile create(String name) throws IOException {
        return slow(io.create(name));
    }

    @Override
    public AppendFile openAppend(String name) throws IOException {
        return slow(io.openAppend(name));
    }

    @Override
    public ReadFile openRead(String name) throws IOException {
        return io.openRead(name);
    }

    @Override
    public byte[] readAll(String name) throws IOException {
        return io.readAll(name);
    }

    @Override
    public long size(String name) throws IOException {
        return io.size(name);
    }

    @Override
    public boolean exists(String name) throws IOException {
        return io.exists(name);
    }

    @Override
    public List<String> list() throws IOException {
        return io.list();
    }

    @Override
    public void delete(String name) throws IOException {
        io.delete(name);
    }

    @Override
    public void rename(String from, String to) throws IOException {
        io.rename(from, to);
    }

    @Override
    public void truncate(String name, long size) throws IOException {
        io.truncate(name, size);
    }

    @Override
    public void syncDirectory() throws IOException {
        io.syncDirectory();
    }
}
