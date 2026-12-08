package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Change;
import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.txn.FeedSettings;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Changefeeds (slice 5 plan §1 item 5, C-8, C-9), on every host. The feed checker: a workload of transactions on three
 * tables from several threads, with feeds subscribed as it runs, from the past or from now, of random tables, read by
 * consumers some of which are slow. Each feed is held against the commits the workload saw acknowledged:
 * <ul>
 *   <li>it gives every commit after its start that wrote one of its tables, once, in commit-timestamp order, with
 *       exactly the changes it made to those tables;</li>
 *   <li>its watermarks rise, and nothing at or below one comes after it.</li>
 * </ul>
 * Then: through a restart inside the window, beyond the window, with a snapshot, with a consumer that falls behind,
 * and a micro-commit at a feed's watermark.
 */
final class FeedTest {

    /** Small sizes, so the log rolls and memtables flush. */
    static final ShardSettings SETTINGS = ShardSettings.defaults()
            .with(new StoreConfig(new LogConfig(8 << 10, 1 << 20), 16 << 10, 1024, 3, 2.0, 6));

    static final List<String> TABLES = List.of("a", "b", "c");

    static TableDef table(String name) {
        return TableDef.builder(name)
                .column("name", ColumnType.TEXT).notNull()
                .column("n", ColumnType.INT4)
                .build();
    }

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    Engine open(ShardSettings settings) throws IOException {
        driver = new LocalDriver();
        Engine e = Hosts.open(io, settings, driver);
        open.add(e);
        return e;
    }

    Engine open() throws IOException {
        return open(SETTINGS);
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static void tables(Engine e) {
        for (String t : TABLES) {
            assertTrue(e.ddl(Ddl.createTable(table(t))).committed());
        }
    }

    /** A commit the workload saw acknowledged: when, and each row it wrote, as the row after or null. */
    record Committed(Timestamp ts, Map<String, Map<Id, Row>> changes) {
    }

    /** What a consumer read from one feed. */
    static final class Read {
        final FeedOptions options;
        final Timestamp start;
        final List<FeedEvent> events = new CopyOnWriteArrayList<>();
        volatile Throwable failure;

        Read(FeedOptions options, Timestamp start) {
            this.options = options;
            this.start = start;
        }
    }

    // ---- the feed checker ----

    @Test
    void everyFeedGivesEveryCommitAfterItsStartOnceInOrderWithWatermarks() throws Exception {
        Engine e = open();
        tables(e);
        long seed = Long.getLong("knowledge.feed.seed", System.nanoTime());
        Random random = new Random(seed);
        ConcurrentSkipListMap<Timestamp, Committed> commits = new ConcurrentSkipListMap<>();
        Map<String, List<Id>> live = new ConcurrentHashMap<>();
        TABLES.forEach(t -> live.put(t, new CopyOnWriteArrayList<>()));
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            long s = random.nextLong();
            writers.add(Thread.ofPlatform().name("writer-" + w).start(() -> write(e, new Random(s), live, commits,
                    stop)));
        }
        List<Read> reads = new CopyOnWriteArrayList<>();
        List<Thread> consumers = new ArrayList<>();
        List<Changefeed> feeds = new ArrayList<>();
        try {
            for (int f = 0; f < 8; f++) {
                Thread.sleep(20 + random.nextInt(60));
                FeedOptions options = f % 3 == 0 ? FeedOptions.now() : FeedOptions.from(pastOf(commits, random));
                if (random.nextBoolean()) {
                    List<String> some = new ArrayList<>(TABLES);
                    Collections.shuffle(some, random);
                    options = options.tables(some.subList(0, 1 + random.nextInt(2)).toArray(String[]::new));
                }
                Changefeed feed = e.feed(options);
                feeds.add(feed);
                Read read = new Read(options, feed.position());
                reads.add(read);
                boolean slow = f % 4 == 1;
                consumers.add(Thread.ofPlatform().name("consumer-" + f).start(() -> consume(feed, read, slow, stop)));
            }
            Thread.sleep(300);
        } finally {
            stop.set(true);
            for (Thread t : writers) {
                t.join(60_000);
            }
        }
        // The last commit's timestamp: every feed is read until it has passed it.
        Timestamp last = commits.isEmpty() ? Timestamp.ZERO : commits.lastKey();
        for (int i = 0; i < reads.size(); i++) {
            consumers.get(i).join(60_000);
            Read read = reads.get(i);
            Changefeed feed = feeds.get(i);
            long until = System.nanoTime() + 30_000_000_000L;
            while (read.failure == null && feed.position().compareTo(last) < 0 && System.nanoTime() < until) {
                FeedEvent ev = feed.poll(Duration.ofMillis(50));
                if (ev != null) {
                    read.events.add(ev);
                }
            }
            feed.close();
        }
        System.out.println("[feeds] seed " + seed + ", " + commits.size() + " commits, " + reads.size() + " feeds on "
                + Hosts.name());
        assertTrue(commits.size() > 50, "too few commits: " + commits.size());
        for (Read read : reads) {
            if (read.failure != null) {
                throw new AssertionError("a feed failed (seed " + seed + ")", read.failure);
            }
            check(read, commits, last, seed);
        }
    }

    /** Some timestamp the workload has passed, often an acknowledged commit's, now and then just below one. */
    static Timestamp pastOf(ConcurrentSkipListMap<Timestamp, Committed> commits, Random random) {
        List<Timestamp> seen = new ArrayList<>(commits.keySet());
        if (seen.isEmpty()) {
            return Timestamp.ZERO;
        }
        Timestamp t = seen.get(random.nextInt(seen.size()));
        return random.nextBoolean() ? t : t.previous();
    }

    /** One writer: transactions of one to three writes, each to a different row, until told to stop. */
    static void write(Engine e, Random r, Map<String, List<Id>> live, Map<Timestamp, Committed> commits,
                      AtomicBoolean stop) {
        int n = 0;
        while (!stop.get()) {
            Map<String, Map<Id, Row>> changes = new TreeMap<>();
            Set<Id> touched = new HashSet<>();
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int k = 1 + r.nextInt(3); k > 0; k--) {
                    String table = TABLES.get(r.nextInt(TABLES.size()));
                    List<Id> ids = live.get(table);
                    int op = ids.size() < 5 ? 0 : r.nextInt(4);
                    Id id = op == 0 ? null : ids.get(r.nextInt(ids.size()));
                    if (id != null && !touched.add(id)) {
                        continue;
                    }
                    Row row = Row.of("r" + n++, r.nextInt(1000));
                    switch (op) {
                        case 0 -> {
                            id = t.insert(table, row);
                            touched.add(id);
                        }
                        case 3 -> {
                            t.delete(table, id);
                            row = null;
                        }
                        default -> t.update(table, id, row);
                    }
                    changes.computeIfAbsent(table, x -> new TreeMap<>(Id::compareTo)).put(id, row);
                }
                if (changes.isEmpty()) {
                    continue;
                }
                Outcome o = t.commit(CommitOptions.none());
                if (o instanceof Outcome.Committed c) {
                    commits.put(c.commitTs(), new Committed(c.commitTs(), changes));
                    changes.forEach((table, rows) -> rows.forEach((id, row) -> {
                        if (row == null) {
                            live.get(table).remove(id);
                        } else if (!live.get(table).contains(id)) {
                            live.get(table).add(id);
                        }
                    }));
                }
            } catch (EngineException x) {
                // a row deleted by another writer since it was picked: this transaction is given up
            }
        }
    }

    /** A consumer: reads until told to stop, a slow one pausing now and then so that its feed falls behind. */
    static void consume(Changefeed feed, Read read, boolean slow, AtomicBoolean stop) {
        int n = 0;
        try {
            while (!stop.get()) {
                FeedEvent e = feed.poll(Duration.ofMillis(20));
                if (e != null) {
                    read.events.add(e);
                    if (slow && ++n % 50 == 0) {
                        Thread.sleep(100);
                    }
                }
            }
        } catch (Throwable t) {
            read.failure = t;
        }
    }

    /** Holds one feed's events against the commits acknowledged. */
    static void check(Read read, Map<Timestamp, Committed> commits, Timestamp last, long seed) {
        String what = "a feed from " + read.start + " of " + (read.options.tables().isEmpty() ? "every table"
                : read.options.tables()) + " (seed " + seed + ")";
        List<FeedEvent.Commit> given = new ArrayList<>();
        Timestamp position = read.start;
        Timestamp watermark = read.start;
        for (FeedEvent ev : read.events) {
            switch (ev) {
                case FeedEvent.Commit c -> {
                    assertTrue(c.commitTs().isAfter(position), what + ": " + c.commitTs() + " after " + position);
                    assertTrue(c.commitTs().isAfter(watermark), what + ": " + c.commitTs()
                            + " after the watermark " + watermark);
                    position = c.commitTs();
                    given.add(c);
                }
                case FeedEvent.Watermark w -> {
                    assertTrue(w.at().isAfter(position), what + ": a watermark " + w.at() + " rises past "
                            + position);
                    position = w.at();
                    watermark = w.at();
                }
                case FeedEvent.Rows r -> fail(what + ": rows from a feed with no snapshot");
            }
        }
        assertTrue(position.compareTo(last) >= 0, what + ": read only to " + position + " of " + last);
        List<Timestamp> expected = new ArrayList<>();
        for (Committed c : commits.values()) {
            if (c.ts().isAfter(read.start) && c.changes().keySet().stream().anyMatch(read.options::gives)) {
                expected.add(c.ts());
            }
        }
        List<Timestamp> got = given.stream().map(FeedEvent.Commit::commitTs).toList();
        assertEquals(expected, got, what + ": the commits");
        for (FeedEvent.Commit c : given) {
            Map<String, Map<Id, Row>> want = new TreeMap<>();
            commits.get(c.commitTs()).changes().forEach((table, rows) -> {
                if (read.options.gives(table)) {
                    want.put(table, rows);
                }
            });
            Map<String, Map<Id, Row>> have = new TreeMap<>();
            for (Change ch : c.changes()) {
                Row before = have.computeIfAbsent(ch.table(), x -> new TreeMap<>(Id::compareTo)).put(ch.id(), ch.row());
                assertTrue(before == null, what + ": " + ch.id() + " twice in one commit");
            }
            assertEquals(want, have, what + ": the changes of " + c.commitTs());
        }
    }

    // ---- the window ----

    @Test
    void aFeedFromThePastIsGivenFromTheLogThroughARestartInsideTheWindow() throws IOException {
        Engine e = open();
        tables(e);
        Timestamp start = commit(e, "a", "before").commitTs();
        List<Timestamp> after = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            after.add(commit(e, TABLES.get(i % 3), "row " + i).commitTs());
        }
        e.close();
        open.remove(e);
        Engine again = open();
        try (Changefeed f = again.feed(FeedOptions.from(start))) {
            assertEquals(after, commitsUntil(f, after.getLast()), "every commit after the start, from the log kept");
        }
        try (Changefeed f = again.feed(FeedOptions.from(start).tables("b"))) {
            List<Timestamp> b = new ArrayList<>();
            for (int i = 1; i < after.size(); i += 3) {
                b.add(after.get(i));
            }
            assertEquals(b, commitsUntil(f, b.getLast()), "only b's");
        }
    }

    @Test
    void aFeedFromBeyondTheWindowIsRefusedAsTooOld() throws Exception {
        Engine e = open(SETTINGS.with(new FeedSettings(0, 10_000)));
        tables(e);
        Timestamp start = commit(e, "a", "first").commitTs();
        // With no window the log goes once flushed: write until a flush has taken the start's segment.
        long until = System.nanoTime() + 30_000_000_000L;
        int i = 0;
        while (System.nanoTime() < until) {
            for (int k = 0; k < 50; k++) {
                commit(e, "a", "row " + i++);
            }
            try (Changefeed f = e.feed(FeedOptions.from(start))) {
                f.poll(Duration.ZERO);
            } catch (EngineException x) {
                assertTrue(x.getMessage().contains("feed too old"), x.getMessage());
                return;
            }
        }
        fail("a feed from the first commit was never refused, after " + i + " commits");
    }

    @Test
    void anUnknownTableIsRefused() throws IOException {
        Engine e = open();
        tables(e);
        EngineException x = assertThrows(EngineException.class, () -> e.feed(FeedOptions.now().tables("nope")));
        assertTrue(x.getMessage().contains("no table nope"), x.getMessage());
    }

    // ---- a snapshot, a slow consumer, a micro-commit at a watermark ----

    @Test
    void aFeedWithItsSnapshotGivesTheRowsAtItsStartThenWhatCameAfter() throws IOException {
        Engine e = open();
        tables(e);
        Map<Id, Row> rows = new TreeMap<>(Id::compareTo);
        Timestamp start = null;
        for (int i = 0; i < 2_500; i += 500) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int k = i; k < i + 500; k++) {
                    Row row = Row.of("s" + k, k);
                    rows.put(t.insert("b", row), row);
                }
                start = ((Outcome.Committed) t.commit(CommitOptions.none())).commitTs();
            }
        }
        commit(e, "a", "not given");
        List<Timestamp> after = List.of(commit(e, "b", "after 1").commitTs(), commit(e, "b", "after 2").commitTs());
        try (Changefeed f = e.feed(FeedOptions.from(start).tables("b").withSnapshot())) {
            Map<Id, Row> seen = new TreeMap<>(Id::compareTo);
            int pages = 0;
            FeedEvent ev;
            while ((ev = next(f)) instanceof FeedEvent.Rows r) {
                assertEquals(start, r.at());
                pages++;
                for (Change c : r.rows()) {
                    assertEquals("b", c.table());
                    assertNotNull(c.row());
                    assertTrue(seen.put(c.id(), c.row()) == null, "once each");
                }
            }
            assertEquals(rows, seen, "the rows at the start");
            assertTrue(pages >= 3, "in pages: " + pages);
            assertEquals(new FeedEvent.Watermark(start), ev, "a watermark at the start ends them");
            assertEquals(after, commitsUntil(f, after.getLast()));
        }
    }

    @Test
    void aConsumerThatFallsBehindIsTakenUpAgainWithNoGapAndNoRepeat() throws IOException {
        Engine e = open(SETTINGS.with(new FeedSettings(FeedSettings.DEFAULT.windowMicros(), 20)));
        tables(e);
        try (Changefeed f = e.feed(FeedOptions.now())) {
            List<Timestamp> written = new ArrayList<>();
            for (int i = 0; i < 400; i++) {
                written.add(commit(e, "c", "row " + i).commitTs());   // not read meanwhile: far past the buffer
            }
            assertEquals(written, commitsUntil(f, written.getLast()));
        }
    }

    @Test
    void aMicroCommitAtAFeedsWatermarkIsRefusedIfItsRowChangedSince() throws Exception {
        Engine e = open();
        tables(e);
        try (CommitStream s = e.stream(); Changefeed f = e.feed(FeedOptions.now().tables("a"))) {
            Id id = s.newId("a");
            assertTrue(s.send(List.of(Write.put("a", id, Row.of("one", 1)))).get().committed());
            commitsUntil(f, null);
            // A commit is given only once the engine has applied it: the feed's position is a state its consumer holds.
            Timestamp seen = f.position();
            Outcome ok = s.send(seen, List.of(Write.put("a", id, Row.of("two", 2))), CommitOptions.none()).get();
            assertTrue(ok.committed(), "nothing changed the row since " + seen + ": " + ok);
            Outcome stale = s.send(seen, List.of(Write.put("a", id, Row.of("three", 3))), CommitOptions.none()).get();
            assertInstanceOf(Outcome.Conflict.class, stale, "the row changed since " + seen);
            ExecutionException ahead = assertThrows(ExecutionException.class, () -> s.send(Timestamp.MAX,
                    List.of(Write.put("a", id, Row.of("four", 4))), CommitOptions.none()).get());
            assertTrue(ahead.getCause().getMessage().contains("above what the shard has applied"),
                    ahead.getCause().getMessage());
        }
    }

    // ---- helpers ----

    static Outcome.Committed commit(Engine e, String table, String name) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert(table, Row.of(name, 0));
            Outcome o = t.commit(CommitOptions.none());
            return assertInstanceOf(Outcome.Committed.class, o);
        }
    }

    static FeedEvent next(Changefeed f) {
        FeedEvent e = f.poll(Duration.ofSeconds(30));
        assertNotNull(e, "nothing from the feed in 30 s");
        return e;
    }

    /** The commits a feed gives until one at {@code last}, or the first one if {@code last} is null. */
    static List<Timestamp> commitsUntil(Changefeed f, Timestamp last) {
        List<Timestamp> out = new ArrayList<>();
        Predicate<Timestamp> done = t -> last == null || t.equals(last);
        while (true) {
            if (next(f) instanceof FeedEvent.Commit c) {
                out.add(c.commitTs());
                if (done.test(c.commitTs())) {
                    return out;
                }
                assertFalse(last != null && c.commitTs().isAfter(last), "past " + last + ": " + out);
            }
        }
    }
}
