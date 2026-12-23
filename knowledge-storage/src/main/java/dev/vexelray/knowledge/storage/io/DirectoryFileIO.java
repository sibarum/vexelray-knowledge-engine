package dev.vexelray.knowledge.storage.io;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Stream;

/**
 * {@link FileIO} over a real directory, with {@link FileChannel}.
 *
 * <p>{@link #syncDirectory()} forces the directory itself where the platform allows it (Linux, macOS). Windows does
 * not let Java open a directory to force it; there it does nothing, and the directory's durability rests on NTFS
 * journalling its metadata. Which applies is found once, when this is constructed.
 */
public final class DirectoryFileIO implements FileIO {

    private final Path dir;
    private final boolean canSyncDirectory;

    /** The files of {@code dir}, which is created if missing. */
    public DirectoryFileIO(Path dir) throws IOException {
        this.dir = Files.createDirectories(dir);
        boolean can;
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
            can = true;
        } catch (IOException e) {
            can = false;
        }
        this.canSyncDirectory = can;
    }

    /** The directory. */
    public Path directory() {
        return dir;
    }

    /** The file {@link #lock} holds. */
    public static final String LOCK = "LOCK";

    /**
     * Takes the directory for one user at a time, until what this returns is closed or the process ends: the server
     * while it runs, or the tool that forms replicas, which must not change a store in use.
     *
     * @throws IOException if another has it
     */
    public Closeable lock() throws IOException {
        FileChannel c = FileChannel.open(path(LOCK), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = c.tryLock();
        } catch (OverlappingFileLockException e) {
            lock = null;                        // held in this very process
        }
        if (lock == null) {
            c.close();
            throw new IOException("the directory " + dir + " is in use: a server is running on it");
        }
        return c;                               // which lets go of the lock as it closes
    }

    /** Whether {@link #syncDirectory()} forces the directory on this platform. */
    public boolean syncsDirectory() {
        return canSyncDirectory;
    }

    @Override
    public AppendFile create(String name) throws IOException {
        return new Appender(FileChannel.open(path(name), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
    }

    @Override
    public AppendFile openAppend(String name) throws IOException {
        FileChannel c = FileChannel.open(path(name), StandardOpenOption.WRITE);
        c.position(c.size());
        return new Appender(c);
    }

    @Override
    public ReadFile openRead(String name) throws IOException {
        FileChannel c = FileChannel.open(path(name), StandardOpenOption.READ);
        return new ReadFile() {
            @Override
            public void read(long position, byte[] into, int offset, int length) throws IOException {
                ByteBuffer b = ByteBuffer.wrap(into, offset, length);
                while (b.hasRemaining()) {
                    if (c.read(b, position + b.position() - offset) < 0) {
                        throw new EOFException(name + " ends before " + (position + length));
                    }
                }
            }

            @Override
            public long size() throws IOException {
                return c.size();
            }

            @Override
            public void close() throws IOException {
                c.close();
            }
        };
    }

    @Override
    public byte[] readAll(String name) throws IOException {
        return Files.readAllBytes(path(name));
    }

    @Override
    public long size(String name) throws IOException {
        return Files.size(path(name));
    }

    @Override
    public boolean exists(String name) {
        return Files.isRegularFile(path(name));
    }

    @Override
    public List<String> list() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Override
    public void delete(String name) throws IOException {
        Files.deleteIfExists(path(name));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        Files.move(path(from), path(to), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    @Override
    public void truncate(String name, long size) throws IOException {
        try (FileChannel c = FileChannel.open(path(name), StandardOpenOption.WRITE)) {
            c.truncate(size);
            c.force(true);
        }
    }

    @Override
    public void syncDirectory() throws IOException {
        if (canSyncDirectory) {
            try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
                d.force(true);
            }
        }
    }

    private Path path(String name) {
        return dir.resolve(FileIO.checkName(name));
    }

    private static final class Appender implements AppendFile {

        private final FileChannel channel;

        Appender(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void append(byte[] bytes, int offset, int length) throws IOException {
            ByteBuffer b = ByteBuffer.wrap(bytes, offset, length);
            while (b.hasRemaining()) {
                channel.write(b);
            }
        }

        @Override
        public void force() throws IOException {
            channel.force(false);
        }

        @Override
        public long size() throws IOException {
            return channel.size();
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
