package dev.vexelray.knowledge.storage.io;

import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * An in-memory {@link FileIO} that crashes on demand and loses exactly what {@link FileIO}'s durability rules allow
 * it to lose, for the crash suites (slice 1 plan §8.2).
 *
 * <ul>
 *   <li>{@link #crashAfter(long)} makes the n-th mutating operation (append, force, create, rename, delete, truncate,
 *       directory sync) fail with {@link CrashedException}; so does every operation after it, until
 *       {@link #restart}.</li>
 *   <li>{@link #restart(Survival)} is power coming back: each file keeps its forced bytes and the prefix of its
 *       unforced bytes that the {@link Survival} chooses, possibly with its last kept byte damaged (a torn write);
 *       the directory keeps its synced state and a prefix of the changes since. Handles from before are dead.</li>
 * </ul>
 *
 * It holds no randomness: the test chooses every fault through {@link Survival}, from its own seed. It lives with
 * the storage code rather than in {@code knowledge-testkit} because the storage module's own crash tests need it.
 * Thread-safe.
 */
public final class FaultyFileIO implements FileIO {

    /** What survives a crash. Every choice is the test's. */
    public interface Survival {

        /** How many of the {@code pending} unsynced directory changes survive, in order: 0 to {@code pending}. */
        int keptDirectoryChanges(int pending);

        /** How many of a file's {@code unforced} bytes survive: 0 to {@code unforced}. */
        int keptUnforcedBytes(String name, int unforced);

        /** Whether the last surviving unforced byte of the file is damaged. */
        boolean damaged(String name);

        /** Only what was forced and synced survives. */
        Survival NOTHING_UNFORCED = new Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return 0;
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return 0;
            }

            @Override
            public boolean damaged(String name) {
                return false;
            }
        };

        /** Everything survives, as though the writes had all reached the disk. */
        Survival EVERYTHING = new Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return pending;
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return unforced;
            }

            @Override
            public boolean damaged(String name) {
                return false;
            }
        };
    }

    /** The failure of an operation on a crashed {@link FaultyFileIO}. */
    public static final class CrashedException extends IOException {

        public CrashedException(String message) {
            super(message);
        }
    }

    /** A file's bytes: those up to {@code durable} were forced; the rest may be lost. */
    private static final class Data {
        byte[] buf = new byte[64];
        int size;
        int durable;

        void append(byte[] b, int off, int len) {
            if (size + len > buf.length) {
                buf = Arrays.copyOf(buf, Math.max(buf.length * 2, size + len));
            }
            System.arraycopy(b, off, buf, size, len);
            size += len;
        }
    }

    private sealed interface Change {
    }

    private record Created(String name, Data data) implements Change {
    }

    private record Renamed(String from, String to) implements Change {
    }

    private record Deleted(String name) implements Change {
    }

    private Map<String, Data> synced = new HashMap<>();
    private Map<String, Data> current = new HashMap<>();
    private final List<Change> pending = new ArrayList<>();
    private long operations;
    private long crashAt = Long.MAX_VALUE;
    private boolean crashed;
    private int generation;

    /** Makes the {@code n}-th mutating operation from now crash; {@code n} of 1 is the very next. */
    public synchronized void crashAfter(long n) {
        if (n < 1) {
            throw new IllegalArgumentException("n " + n);
        }
        crashAt = operations + n;
    }

    /** Mutating operations so far. */
    public synchronized long operations() {
        return operations;
    }

    /** Whether it has crashed and not yet restarted. */
    public synchronized boolean crashed() {
        return crashed;
    }

    /**
     * Power returns: what survives is decided by {@code survival}, and everything that survives is now durable. May be
     * called whether or not an operation crashed, to cut the power at an arbitrary point.
     */
    public synchronized void restart(Survival survival) {
        Map<String, Data> after = new HashMap<>(synced);
        int keep = survival.keptDirectoryChanges(pending.size());
        if (keep < 0 || keep > pending.size()) {
            throw new IllegalArgumentException("kept " + keep + " of " + pending.size() + " directory changes");
        }
        for (Change c : pending.subList(0, keep)) {
            apply(after, c);
        }
        pending.clear();
        for (String name : new TreeSet<>(after.keySet())) {     // sorted, so the survival sees a fixed order
            Data d = after.get(name);
            int unforced = d.size - d.durable;
            int kept = survival.keptUnforcedBytes(name, unforced);
            if (kept < 0 || kept > unforced) {
                throw new IllegalArgumentException("kept " + kept + " of " + unforced + " bytes of " + name);
            }
            Data copy = new Data();
            copy.append(d.buf, 0, d.durable + kept);
            if (kept > 0 && survival.damaged(name)) {
                copy.buf[copy.size - 1] ^= 0x5A;
            }
            copy.durable = copy.size;
            after.put(name, copy);
        }
        synced = after;
        current = new HashMap<>(after);
        crashed = false;
        crashAt = Long.MAX_VALUE;
        generation++;
    }

    @Override
    public synchronized AppendFile create(String name) throws IOException {
        mutate();
        FileIO.checkName(name);
        if (current.containsKey(name)) {
            throw new FileAlreadyExistsException(name);
        }
        Data d = new Data();
        current.put(name, d);
        pending.add(new Created(name, d));
        return new Appender(name, d, generation);
    }

    @Override
    public synchronized AppendFile openAppend(String name) throws IOException {
        alive();
        return new Appender(name, data(name), generation);
    }

    @Override
    public synchronized ReadFile openRead(String name) throws IOException {
        alive();
        Data d = data(name);
        int gen = generation;
        return new ReadFile() {
            @Override
            public void read(long position, byte[] into, int offset, int length) throws IOException {
                synchronized (FaultyFileIO.this) {
                    alive(gen);
                    if (position < 0 || position + length > d.size) {
                        throw new EOFException(name + " ends before " + (position + length));
                    }
                    System.arraycopy(d.buf, (int) position, into, offset, length);
                }
            }

            @Override
            public long size() throws IOException {
                synchronized (FaultyFileIO.this) {
                    alive(gen);
                    return d.size;
                }
            }

            @Override
            public void close() {
            }
        };
    }

    @Override
    public synchronized byte[] readAll(String name) throws IOException {
        alive();
        Data d = data(name);
        return Arrays.copyOf(d.buf, d.size);
    }

    @Override
    public synchronized long size(String name) throws IOException {
        alive();
        return data(name).size;
    }

    @Override
    public synchronized boolean exists(String name) throws IOException {
        alive();
        return current.containsKey(name);
    }

    @Override
    public synchronized List<String> list() throws IOException {
        alive();
        return current.keySet().stream().sorted().toList();
    }

    @Override
    public synchronized void delete(String name) throws IOException {
        mutate();
        if (current.remove(name) != null) {
            pending.add(new Deleted(name));
        }
    }

    @Override
    public synchronized void rename(String from, String to) throws IOException {
        mutate();
        FileIO.checkName(to);
        Data d = data(from);
        current.remove(from);
        current.put(to, d);
        pending.add(new Renamed(from, to));
    }

    @Override
    public synchronized void truncate(String name, long size) throws IOException {
        mutate();
        Data d = data(name);
        if (size < 0 || size > d.size) {
            throw new IOException("cannot truncate " + name + " of " + d.size + " bytes to " + size);
        }
        d.size = (int) size;
        d.durable = d.size;                        // truncate is durable when it returns
    }

    @Override
    public synchronized void syncDirectory() throws IOException {
        mutate();
        for (Change c : pending) {
            apply(synced, c);
        }
        pending.clear();
    }

    private static void apply(Map<String, Data> names, Change c) {
        switch (c) {
            case Created(String name, Data data) -> names.put(name, data);
            case Renamed(String from, String to) -> {
                Data d = names.remove(from);
                if (d != null) {
                    names.put(to, d);
                }
            }
            case Deleted(String name) -> names.remove(name);
        }
    }

    private Data data(String name) throws FileNotFoundException {
        Data d = current.get(FileIO.checkName(name));
        if (d == null) {
            throw new FileNotFoundException(name);
        }
        return d;
    }

    /** Counts a mutating operation, crashing it if it is the chosen one. */
    private void mutate() throws CrashedException {
        alive();
        operations++;
        if (operations >= crashAt) {
            crashed = true;
            throw new CrashedException("crashed at operation " + operations);
        }
    }

    private void alive() throws CrashedException {
        if (crashed) {
            throw new CrashedException("crashed");
        }
    }

    private void alive(int gen) throws CrashedException {
        alive();
        if (gen != generation) {
            throw new CrashedException("a handle from before a restart");
        }
    }

    private final class Appender implements AppendFile {

        private final String name;
        private final Data data;
        private final int gen;

        Appender(String name, Data data, int gen) {
            this.name = name;
            this.data = data;
            this.gen = gen;
        }

        @Override
        public void append(byte[] bytes, int offset, int length) throws IOException {
            synchronized (FaultyFileIO.this) {
                alive(gen);
                operations++;
                data.append(bytes, offset, length);    // a crashing append reaches the page cache, not the disk
                if (operations >= crashAt) {
                    crashed = true;
                    throw new CrashedException("crashed appending to " + name);
                }
            }
        }

        @Override
        public void force() throws IOException {
            synchronized (FaultyFileIO.this) {
                alive(gen);
                mutate();
                data.durable = data.size;
            }
        }

        @Override
        public long size() throws IOException {
            synchronized (FaultyFileIO.this) {
                alive(gen);
                return data.size;
            }
        }

        @Override
        public void close() {
        }
    }
}
