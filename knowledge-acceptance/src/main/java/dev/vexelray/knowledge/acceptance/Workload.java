package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.log.LogRecovery;
import dev.vexelray.knowledge.storage.log.LogWriter;
import dev.vexelray.knowledge.time.Hlc;
import dev.vexelray.knowledge.time.PhysicalClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * The acceptance workload (slice 1 plan §8.4), grown with the slice. So far: encode rows and keys, write them as
 * commits through the log on a real directory with group commit and segment rolls, replace a manifest by
 * write-temp, force and atomic rename, then recover the log, decode every row, and check it all in a sorted map.
 * Run as a JVM program and as a native binary built with empty reachability config.
 *
 * <p>Usage: {@code knowledge-workload <empty directory>}. Prints {@code ok <records>} and exits 0, or prints the
 * failure and exits 1. Later steps replace this with the real workload: create tables, write, read back, restart,
 * verify.
 */
public final class Workload {

    /** Commits the run writes. */
    static final int RECORDS = 1000;

    static final List<ColumnType> TYPES = List.of(ColumnType.ID, ColumnType.TEXT, ColumnType.FLOAT8,
            ColumnType.TIMESTAMP, ColumnType.BYTES);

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

    /** Runs the workload in {@code dir} and answers how many records it read back intact. */
    static int run(Path dir) throws IOException {
        DirectoryFileIO io = new DirectoryFileIO(dir);
        LogConfig config = new LogConfig(16 << 10, 1 << 20);    // small segments, so the run rolls a few
        Hlc hlc = new Hlc(PhysicalClock.system(), 500_000);

        try (LogWriter log = LogWriter.open(io, config, LogRecovery.recover(io, config))) {
            for (int i = 0; i < RECORDS; i++) {
                Id id = Id.of(1_700_000_000_000L + i, 7, 1, i);
                byte[] key = Keys.encode(List.of(ColumnType.ID), List.of(id));
                byte[] row = RowCodec.encode(TYPES, row(id, i));
                log.appendCommit(new CommitRecord(i, hlc.now(), null, List.of(new CommitRecord.Write(7, key, row))));
                if (i % 10 == 9) {
                    log.force();                                 // group commit, ten at a time
                }
            }
            log.force();
        }

        try (AppendFile temp = io.create("MANIFEST.tmp")) {
            temp.append("log=1\n".getBytes(StandardCharsets.UTF_8));
            temp.force();
        }
        io.rename("MANIFEST.tmp", "MANIFEST");
        io.syncDirectory();
        if (!new String(io.readAll("MANIFEST"), StandardCharsets.UTF_8).equals("log=1\n")) {
            throw new IllegalStateException("manifest not replaced");
        }

        Map<Id, Row> sorted = new ConcurrentSkipListMap<>();
        for (CommitRecord c : LogRecovery.recover(io, config).commits()) {
            CommitRecord.Write w = c.writes().getFirst();
            Id id = (Id) Keys.decode(w.key()).getFirst();
            Row row = RowCodec.decode(TYPES, w.value());
            if (!row.equals(row(id, (int) c.txnId()))) {
                throw new IllegalStateException("row " + c.txnId() + " came back as " + row);
            }
            sorted.put(id, row);
        }
        if (sorted.size() != RECORDS) {
            throw new IllegalStateException("read " + sorted.size() + " of " + RECORDS);
        }
        if (io.list().stream().filter(n -> n.startsWith("log-")).count() < 3) {
            throw new IllegalStateException("the log did not roll its segments");
        }
        return sorted.size();
    }

    static Row row(Id id, int i) {
        return Row.of(id, "record-" + i + (i % 3 == 0 ? "\0é😀" : ""), i * 0.5,
                Instant.ofEpochSecond(1_700_000_000L + i, 1000L * i), new byte[] {(byte) i, 0, (byte) 0xFF});
    }
}
