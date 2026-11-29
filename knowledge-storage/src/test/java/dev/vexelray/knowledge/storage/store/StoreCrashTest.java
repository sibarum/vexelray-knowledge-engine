package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogCrashTest;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.time.Timestamp;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The crash suite through flush and compaction (slice 1 plan §8.2, step S4). Each seeded run commits batches with
 * group commit, flushes, freezes and compacts with a rising GC horizon, and reopens, all on a {@link FaultyFileIO} that
 * crashes at a chosen operation: inside a commit, a segment write, a manifest replacement, a log deletion, or
 * recovery itself. After each crash the store reopens and:
 *
 * <ul>
 *   <li>opening succeeds: a crash never looks like corruption;</li>
 *   <li>its state equals the state after some prefix of the commits written, at least every acknowledged one: no
 *       acknowledged commit lost, no commit partly present, nothing reordered;</li>
 *   <li>reads at older snapshots the horizon still allows agree with that prefix too.</li>
 * </ul>
 *
 * {@code -Dknowledge.crash.runs} and {@code -Dknowledge.crash.seed=random} as for the log's suite.
 */
final class StoreCrashTest {

    static final StoreConfig SMALL = VersionStoreTest.SMALL;

    @Test
    void everyAcknowledgedCommitSurvivesFlushesAndCompactions() throws IOException {
        int runs = Integer.getInteger("knowledge.crash.runs", 1_000);
        String seedProperty = System.getProperty("knowledge.crash.seed", "0");
        long first = seedProperty.equals("random") ? new Random().nextLong() >>> 16 : Long.parseLong(seedProperty);
        long[] totals = new long[4];
        for (long seed = first; seed < first + runs; seed++) {
            try {
                run(seed, totals);
            } catch (AssertionError | IOException e) {
                throw new AssertionError("seed " + seed + ": " + e.getMessage(), e);
            }
        }
        if (runs < 100) {
            return;                                 // one seed, reproducing a failure: no coverage to judge
        }
        assertTrue(totals[0] > runs * 10L, "too few acknowledged commits checked: " + totals[0]);
        assertTrue(totals[1] > runs / 2, "too few crashes inside a flush: " + totals[1]);
        assertTrue(totals[2] > runs / 4, "too few crashes inside a compaction: " + totals[2]);
        assertTrue(totals[3] > runs, "too few crashes recovered with segments live: " + totals[3]);
    }

    static void run(long seed, long[] totals) throws IOException {
        Random r = new Random(seed);
        FaultyFileIO io = new FaultyFileIO();
        List<CommitRecord> written = new ArrayList<>();
        int acknowledged = 0;
        long txn = 0;
        Timestamp horizon = Timestamp.ZERO;
        for (int crash = 0; crash < 5; crash++) {
            io.crashAfter(1 + r.nextInt(r.nextBoolean() ? 15 : 150));
            int inside = -1;                       // 1: a flush, 2: a compaction
            try {
                VersionStore store = VersionStore.open(io, SMALL);
                while (true) {
                    int action = r.nextInt(10);
                    if (action < 6) {
                        List<CommitRecord> batch = new ArrayList<>();
                        for (int i = 0; i < 1 + r.nextInt(3); i++) {
                            batch.add(Model.commit(r, txn, Timestamp.ofMicros(10 + 10 * txn)));
                            txn++;
                        }
                        List<LogPosition> at = new ArrayList<>();
                        for (CommitRecord c : batch) {
                            written.add(c);
                            at.add(store.append(c));
                        }
                        store.force();
                        acknowledged = written.size();
                        for (int i = 0; i < batch.size(); i++) {
                            store.apply(batch.get(i), at.get(i));
                        }
                    } else if (action < 8) {
                        inside = 1;
                        store.freeze();
                        store.flushStep();
                    } else {
                        inside = 2;
                        horizon = VersionStoreTest.rise(r, horizon, written.subList(0, acknowledged));
                        if (action == 8) {
                            store.compactStep(horizon);
                        } else {
                            store.compactAll(horizon);
                        }
                    }
                    inside = -1;
                }
            } catch (FaultyFileIO.CrashedException expected) {
                assertTrue(io.crashed());
            }
            totals[1] += inside == 1 ? 1 : 0;
            totals[2] += inside == 2 ? 1 : 0;
            io.restart(LogCrashTest.survival(r));

            VersionStore store = VersionStore.open(io, SMALL);
            // Which prefix survived? Prefixes can look alike at the newest snapshot (a later commit can undo an
            // earlier one), so compare at the timestamp of every commit that may or may not have survived as well,
            // where any two candidate prefixes differ. Those are all above the horizon, which only acknowledged
            // commits' timestamps set.
            List<Timestamp> probes = new ArrayList<>(List.of(Timestamp.MAX));
            for (CommitRecord c : written.subList(acknowledged, written.size())) {
                probes.add(c.commitTs());
            }
            List<Map<String, String>> seen = new ArrayList<>();
            for (Timestamp at : probes) {
                seen.add(Model.state(store, at));
            }
            int prefix = -1;
            for (int k = written.size(); k >= acknowledged && prefix < 0; k--) {
                boolean all = true;
                for (int p = 0; p < probes.size() && all; p++) {
                    all = Model.state(written.subList(0, k), probes.get(p)).equals(seen.get(p));
                }
                if (all) {
                    prefix = k;
                }
            }
            if (prefix < 0) {
                fail("the recovered state is no prefix of at least " + acknowledged + " of " + written.size()
                        + " commits: " + seen.getFirst());
            }
            written = new ArrayList<>(written.subList(0, prefix));
            acknowledged = prefix;
            for (int q = 0; q < 3 && !written.isEmpty(); q++) {
                Timestamp at = written.get(r.nextInt(written.size())).commitTs();
                if (at.compareTo(horizon) >= 0) {
                    assertEquals(Model.state(written, at), Model.state(store, at), "state at " + at);
                }
            }
            totals[0] += acknowledged;
            totals[3] += store.segmentCount() > 0 ? 1 : 0;
            store.close();
        }
    }
}
