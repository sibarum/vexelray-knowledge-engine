package dev.vexelray.knowledge.acceptance;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.zip.CRC32C;

/**
 * The acceptance workload (slice 1 plan §8.4). In S0 it is a smoke run of the JDK pieces the engine leans on, so a
 * native-image surprise in any of them shows up in the first step (plan §11): it appends CRC32C-framed records to a
 * file through a {@link FileChannel} and forces them, replaces a manifest by write-temp, force and atomic rename,
 * reads the records back by position into a {@link ConcurrentSkipListMap}, and checks every checksum and the order.
 *
 * <p>Usage: {@code knowledge-workload <empty directory>}. Prints {@code ok <records>} and exits 0, or prints the
 * failure and exits 1. Later steps replace the body with the real workload: create tables, write, read back, restart,
 * verify.
 */
public final class Workload {

    /** Records the smoke run writes. */
    static final int RECORDS = 1000;

    private Workload() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: knowledge-workload <directory>");
            System.exit(2);
        }
        try {
            int read = run(Path.of(args[0]));
            System.out.println("ok " + read);
        } catch (IOException | RuntimeException e) {
            System.out.println("failed: " + e);
            System.exit(1);
        }
    }

    /** Runs the smoke workload in {@code dir} and answers how many records it read back intact. */
    static int run(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path log = dir.resolve("smoke.log");

        // Append framed records (length | crc32c | payload) and force once, as group commit will.
        try (FileChannel out = FileChannel.open(log, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (int i = RECORDS - 1; i >= 0; i--) {
                byte[] payload = ("record-" + i).getBytes(StandardCharsets.UTF_8);
                ByteBuffer frame = ByteBuffer.allocate(8 + payload.length);
                frame.putInt(payload.length).putInt(crc(payload)).put(payload).flip();
                while (frame.hasRemaining()) {
                    out.write(frame);
                }
            }
            out.force(true);
        }

        // Replace the manifest as the store will: write a temporary file, force it, rename it into place.
        Path manifest = dir.resolve("MANIFEST");
        Path temp = dir.resolve("MANIFEST.tmp");
        byte[] body = ("log=" + log.getFileName() + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            out.write(ByteBuffer.wrap(body));
            out.force(true);
        }
        Files.move(temp, manifest, StandardCopyOption.ATOMIC_MOVE);
        if (!Files.readString(manifest).equals("log=smoke.log\n")) {
            throw new IllegalStateException("manifest not replaced");
        }

        // Read back by position, checking every frame, into a sorted map.
        Map<String, Integer> sorted = new ConcurrentSkipListMap<>();
        try (FileChannel in = FileChannel.open(log, StandardOpenOption.READ)) {
            long at = 0;
            long size = in.size();
            while (at < size) {
                ByteBuffer header = readFully(in, at, 8);
                int length = header.getInt();
                int expected = header.getInt();
                byte[] payload = readFully(in, at + 8, length).array();
                if (crc(payload) != expected) {
                    throw new IllegalStateException("bad checksum at " + at);
                }
                sorted.put(new String(payload, StandardCharsets.UTF_8), sorted.size());
                at += 8 + length;
            }
        }
        if (sorted.size() != RECORDS) {
            throw new IllegalStateException("read " + sorted.size() + " of " + RECORDS);
        }
        String previous = "";
        for (String key : sorted.keySet()) {
            if (key.compareTo(previous) <= 0) {
                throw new IllegalStateException("out of order: " + previous + ", " + key);
            }
            previous = key;
        }
        return sorted.size();
    }

    private static int crc(byte[] bytes) {
        CRC32C crc = new CRC32C();
        crc.update(bytes);
        return (int) crc.getValue();
    }

    private static ByteBuffer readFully(FileChannel in, long at, int length) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(length);
        while (b.hasRemaining()) {
            if (in.read(b, at + b.position()) < 0) {
                throw new IllegalStateException("short read at " + at);
            }
        }
        return b.flip();
    }
}
