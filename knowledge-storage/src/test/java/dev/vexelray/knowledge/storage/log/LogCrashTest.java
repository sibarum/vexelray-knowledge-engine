package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The crash suite on the log alone (slice 1 plan §8.2, step S3). Each seeded run writes batches of commits, forcing
 * after each (group commit), on a {@link FaultyFileIO} that crashes at a chosen operation, anywhere: an append, a
 * force, a seal, a segment's creation, or the repairs of reopening. Power returns with a random part of the unforced
 * bytes and unsynced directory changes surviving, torn at random. After every crash:
 *
 * <ul>
 *   <li>recovery succeeds: a crash never looks like corruption;</li>
 *   <li>every acknowledged commit (forced before the crash) is there;</li>
 *   <li>the recovered commits are a prefix of the commits written, in order, each whole and exact: nothing partial,
 *       nothing reordered, nothing invented.</li>
 * </ul>
 *
 * Several crashes per run, so recovery is tested from states earlier recoveries left. CI runs a fixed set of seeds.
 * {@code -Dknowledge.crash.runs=N} runs more, and {@code -Dknowledge.crash.seed=random} picks a random first seed,
 * printed with any failure.
 */
public final class LogCrashTest {

    static final LogConfig SMALL = new LogConfig(300, 4096);

    @Test
    void everyAcknowledgedCommitSurvivesAndNothingElseIsInvented() throws IOException {
        int runs = Integer.getInteger("knowledge.crash.runs", 2_000);
        String seedProperty = System.getProperty("knowledge.crash.seed", "0");
        long first = seedProperty.equals("random") ? new Random().nextLong() >>> 16 : Long.parseLong(seedProperty);
        long[] totals = new long[3];
        for (long seed = first; seed < first + runs; seed++) {
            try {
                run(seed, totals);
            } catch (AssertionError | IOException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        // The suite has teeth only if crashes keep acknowledged work at risk and leave unforced work to lose.
        if (runs < 100) {
            return;                                 // one seed, reproducing a failure: no coverage to judge
        }
        assertTrue(totals[0] > runs * 20L, "too few acknowledged commits checked: " + totals[0]);
        assertTrue(totals[1] > runs, "too few crashes lost unacknowledged commits: " + totals[1]);
        assertTrue(totals[2] > runs, "too few crashes kept unacknowledged commits: " + totals[2]);
    }

    static void run(long seed, long[] totals) throws IOException {
        Random r = new Random(seed);
        FaultyFileIO io = new FaultyFileIO();
        List<CommitRecord> written = new ArrayList<>();
        int acknowledged = 0;
        long txn = 0;
        for (int crash = 0; crash < 6; crash++) {
            io.crashAfter(1 + r.nextInt(r.nextBoolean() ? 8 : 80));
            try {
                LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL));
                while (true) {
                    int batch = 1 + r.nextInt(4);
                    for (int i = 0; i < batch; i++) {
                        CommitRecord c = Commits.random(r, txn++);
                        written.add(c);
                        w.appendCommit(c);
                    }
                    w.force();
                    acknowledged = written.size();
                }
            } catch (FaultyFileIO.CrashedException expected) {
                assertTrue(io.crashed());
            }
            io.restart(survival(r));

            LogRecovery.Recovered rec = LogRecovery.recover(io, SMALL);
            List<CommitRecord> recovered = rec.commits();
            assertTrue(recovered.size() >= acknowledged,
                    "lost acknowledged commits: " + recovered.size() + " of " + acknowledged);
            assertTrue(recovered.size() <= written.size(), "more commits than were written");
            assertEquals(written.subList(0, recovered.size()), recovered, "not a prefix of what was written");
            totals[0] += acknowledged;
            totals[1] += recovered.size() < written.size() ? 1 : 0;
            totals[2] += recovered.size() > acknowledged ? 1 : 0;
            written = new ArrayList<>(recovered);       // what survived is now on disk for good
            acknowledged = written.size();
        }
    }

    /** A random survival: anything from nothing to everything unforced, sometimes torn. */
    public static FaultyFileIO.Survival survival(Random r) {
        int mode = r.nextInt(4);
        return new FaultyFileIO.Survival() {
            @Override
            public int keptDirectoryChanges(int pending) {
                return mode == 0 ? 0 : mode == 1 ? pending : r.nextInt(pending + 1);
            }

            @Override
            public int keptUnforcedBytes(String name, int unforced) {
                return mode == 0 ? 0 : mode == 1 ? unforced : r.nextInt(unforced + 1);
            }

            @Override
            public boolean damaged(String name) {
                return mode >= 2 && r.nextBoolean();
            }
        };
    }

    @Test
    void theSuiteCrashesEverywhere() throws IOException {
        // A check on the suite itself: over the fixed seeds, crashes land in each kind of operation the writer does.
        int[] counts = new int[2];
        for (long seed = 0; seed < 300; seed++) {
            Random r = new Random(seed);
            FaultyFileIO io = new FaultyFileIO();
            io.crashAfter(1 + r.nextInt(80));
            try {
                LogWriter w = LogWriter.open(io, SMALL, LogRecovery.recover(io, SMALL));
                for (long txn = 0; ; txn++) {
                    w.appendCommit(Commits.random(r, txn));
                    w.force();
                }
            } catch (FaultyFileIO.CrashedException e) {
                counts[e.getMessage().contains("appending") ? 0 : 1]++;
            }
        }
        assertTrue(counts[0] > 20 && counts[1] > 20, "appends " + counts[0] + ", others " + counts[1]);
        if (counts[0] + counts[1] != 300) {
            fail("a run did not crash");
        }
    }
}
