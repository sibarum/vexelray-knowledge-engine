package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.io.ReadFile;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Files whose next force can be held open, so a test can look at a shard while a batch is in flight. */
final class HeldForce implements FileIO {

    /** One force held: {@code reached} once a thread is in it, which goes on after {@code release}. */
    record Hold(CountDownLatch reached, CountDownLatch release) {
    }

    private final FileIO io;
    private volatile Hold hold;

    HeldForce(FileIO io) {
        this.io = io;
    }

    /** Holds the next force of any file. */
    Hold next() {
        hold = new Hold(new CountDownLatch(1), new CountDownLatch(1));
        return hold;
    }

    private void forcing() throws IOException {
        Hold h = hold;
        if (h == null) {
            return;
        }
        hold = null;
        h.reached.countDown();
        try {
            if (!h.release.await(60, TimeUnit.SECONDS)) {
                throw new IOException("a held force was never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted in a held force", e);
        }
    }

    private AppendFile held(AppendFile f) {
        return new AppendFile() {
            @Override
            public void append(byte[] bytes, int offset, int length) throws IOException {
                f.append(bytes, offset, length);
            }

            @Override
            public void force() throws IOException {
                forcing();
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
        return held(io.create(name));
    }

    @Override
    public AppendFile openAppend(String name) throws IOException {
        return held(io.openAppend(name));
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
