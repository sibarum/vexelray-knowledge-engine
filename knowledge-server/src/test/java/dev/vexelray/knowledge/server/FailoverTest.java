package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RunOptions;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.TableDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failover for real (slice 7 plan §1 items 4 and 5): three server processes on this machine, whose leader is killed,
 * paused and cut off while writers and streams run. {@code -Dknowledge.failover.kills} sets how often it is killed.
 */
final class FailoverTest {

    /** Item 4: writes are accepted again within this. */
    static final long WITHIN_MILLIS = 5_000;

    static final TableDef PROBE = TableDef.builder("probe").column("value", ColumnType.TEXT).notNull().build();

    @TempDir
    Path dir;

    static ClientEngine connect(String to) {
        return KnowledgeClient.connect(to, ClientHost.credentials(to));
    }

    /**
     * Writers of items, each by a commit or a micro-commit with a key of its own. They keep what they were told of each,
     * and settle by its key what they were not told of.
     */
    static final class Writing {
        final Engine e;
        final Set<String> acknowledged = ConcurrentHashMap.newKeySet();
        final Set<String> refused = ConcurrentHashMap.newKeySet();
        final AtomicInteger settled = new AtomicInteger();
        final AtomicInteger there = new AtomicInteger();
        final AtomicLong next = new AtomicLong();
        final AtomicBoolean stop = new AtomicBoolean();
        final ConcurrentLinkedQueue<Throwable> failed = new ConcurrentLinkedQueue<>();
        final List<Thread> threads = new ArrayList<>();

        Writing(Engine e, int writers) {
            this.e = e;
            for (int i = 0; i < writers; i++) {
                start("writer-" + i, this::commit);
            }
            start("streamer", this::stream);
        }

        private void start(String name, Runnable work) {
            threads.add(Thread.ofPlatform().name(name).start(() -> {
                try {
                    work.run();
                } catch (Throwable x) {
                    failed.add(x);
                }
            }));
        }

        private void commit() {
            while (!stop.get()) {
                String name = "commit-" + next.incrementAndGet();
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    t.insert("item", Row.of(name));
                    ended(name, t.commit(CommitOptions.idempotencyKey(bytes(name))));
                } catch (EngineException x) {
                    settle(name);
                }
            }
        }

        private void stream() {
            try (CommitStream s = e.stream()) {
                List<String> lost = new ArrayList<>();
                ConcurrentLinkedQueue<String> unknown = new ConcurrentLinkedQueue<>();
                while (!stop.get()) {
                    String name = "stream-" + next.incrementAndGet();
                    try {
                        s.send(List.of(Write.put("item", s.newId("item"), Row.of(name))), CommitOptions.idempotencyKey(bytes(name)))
                                .whenComplete((o, x) -> {
                                    if (x == null) {
                                        ended(name, o);
                                    } else {
                                        unknown.add(name);
                                    }
                                });
                    } catch (EngineException x) {
                        lost.add(name);
                    }
                    for (String u; (u = unknown.poll()) != null; ) {
                        settle(u);
                    }
                    pause(1);
                }
                PriorityLinkTest.until(() -> s.inFlight() == 0, "the stream's last are answered");
                lost.addAll(unknown);
                lost.forEach(this::settle);
            } catch (InterruptedException x) {
                throw new IllegalStateException(x);
            }
        }

        private void ended(String name, Outcome o) {
            (o.committed() ? acknowledged : refused).add(name);
        }

        /** Asks how {@code name} ended until it is told. */
        private void settle(String name) {
            long until = System.nanoTime() + 60_000_000_000L;
            while (true) {
                try {
                    Optional<Outcome> o = e.settle(bytes(name));
                    settled.incrementAndGet();
                    if (o.isPresent() && o.get().committed()) {
                        there.incrementAndGet();
                    }
                    (o.isPresent() && o.get().committed() ? acknowledged : refused).add(name);
                    return;
                } catch (EngineException x) {
                    if (System.nanoTime() > until) {
                        throw x;
                    }
                    pause(5);
                }
            }
        }

        /** Stops them, and checks that the store has just what they were told it has. */
        void stop(Engine e, String what) throws Exception {
            stop.set(true);
            for (Thread t : threads) {
                t.join(90_000);
                assertTrue(!t.isAlive(), t.getName() + " goes on");
            }
            assertEquals(List.of(), List.copyOf(failed));
            List<String> has = e.run(RunOptions.snapshot(), t -> {
                List<String> all = new ArrayList<>();
                try (var c = t.scan("item")) {
                    while (c.next()) {
                        all.add((String) c.row().get(0));
                    }
                }
                return all;
            });
            System.out.println("[failover] " + what + ": " + acknowledged.size() + " acknowledged, " + refused.size()
                    + " not applied, " + settled + " settled by key, of which " + there + " were there");
            assertEquals(new TreeSet<>(acknowledged), new TreeSet<>(has));
            assertEquals(has.size(), Set.copyOf(has).size(), "each once");
        }
    }

    static byte[] bytes(String name) {
        return name.getBytes(StandardCharsets.UTF_8);
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A cluster with its tables, a client that knows every address, and what writes through it. */
    private void with(String what, Work work) throws Exception {
        try (Servers3 servers = new Servers3(dir)) {
            with(servers, servers.all(), what, work);
        }
    }

    /** {@code servers} with their tables, a client given {@code address}, and what writes through it. */
    static void with(Servers3 servers, String address, String what, Work work) throws Exception {
        try (ClientEngine e = connect(address)) {
            assertTrue(e.ddl(Ddl.createTable(Replicas3.ITEM)).committed());
            assertTrue(e.ddl(Ddl.createTable(PROBE)).committed());
            Id counter = RunTest.counter(e);
            RunTest.Counting counting = new RunTest.Counting(e, counter, 2);
            Writing writing = new Writing(e, 2);
            try {
                work.run(servers, e, counter);
            } finally {
                counting.stop.set(true);
                writing.stop.set(true);
            }
            counting.stop(e, counter, what);
            writing.stop(e, what);
        } catch (Throwable x) {
            System.out.println(servers.logs());
            throw x;
        }
    }

    interface Work {
        void run(Servers3 servers, ClientEngine e, Id counter) throws Exception;
    }

    /** Item 4. */
    @Test
    void theLeaderIsKilledTenTimes() throws Exception {
        int kills = Integer.getInteger("knowledge.failover.kills", 10);
        long[] took = new long[kills];
        with("killed " + kills + " times", (servers, e, counter) -> {
            for (int i = 0; i < kills; i++) {
                servers.whole(e);
                int leader = Servers3.leader(e);
                long from = System.nanoTime();
                servers.kill(leader);
                probe(e);
                took[i] = (System.nanoTime() - from) / 1_000_000;
                servers.launch(leader);
            }
        });
        System.out.println("[failover] writes accepted again after, in ms: " + Arrays.toString(took));
        assertTrue(Arrays.stream(took).max().orElseThrow() < WITHIN_MILLIS, Arrays.toString(took));
    }

    /**
     * What a client sees who knows only the replica that led, while a row is counted up by one who knows them all: each
     * read must be of no less than what was acknowledged when it was asked for.
     */
    private static final class Watching implements AutoCloseable {
        final ClientEngine old;
        final AtomicInteger acknowledged = new AtomicInteger();
        final AtomicBoolean stop = new AtomicBoolean();
        final ConcurrentLinkedQueue<String> wrong = new ConcurrentLinkedQueue<>();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicLong lastRead = new AtomicLong();
        final AtomicLong lastWrite = new AtomicLong();
        final List<Thread> threads = new ArrayList<>();

        /** Who counts the row up; {@code null} while nobody does. */
        volatile Engine counting;

        /** Counting and writing from the start, or only once {@link #counting} is set. */
        Watching(ClientEngine e, String at, boolean writing) {
            counting = writing ? e : null;
            old = connect(at);
            Id row = e.run(RunOptions.snapshot(), t -> t.insert("probe", Row.of("0")));
            repeat("counts", () -> {
                Engine by = counting;
                if (by == null) {
                    pause(1);
                    return;
                }
                int n = acknowledged.get() + 1;
                by.run(RunOptions.snapshot(), t -> {
                    t.update("probe", row, Row.of("" + n));
                    return null;
                });
                acknowledged.set(n);
            });
            repeat("reads", () -> {
                int least = acknowledged.get();
                int is;
                try (Txn t = old.begin(TxnOptions.snapshot())) {
                    is = Integer.parseInt((String) t.get("probe", row).orElseThrow().get(0));
                }
                lastRead.set(System.nanoTime());
                reads.incrementAndGet();
                if (is < least) {
                    wrong.add("read " + is + " once " + least + " was acknowledged");
                }
            });
            if (!writing) {
                return;
            }
            repeat("writes", () -> {
                try (Txn t = old.begin(TxnOptions.snapshot())) {
                    t.insert("probe", Row.of("x"));
                    if (t.commit(CommitOptions.none()).committed()) {
                        lastWrite.set(System.nanoTime());
                    }
                }
            });
        }

        private void repeat(String name, Runnable once) {
            threads.add(Thread.ofPlatform().name(name).start(() -> {
                while (!stop.get()) {
                    try {
                        once.run();
                    } catch (EngineException x) {
                        pause(1);               // it does not serve, or the client is closed
                    }
                }
            }));
        }

        @Override
        public void close() throws Exception {
            stop.set(true);
            old.close();
            for (Thread t : threads) {
                t.join(90_000);
                assertTrue(!t.isAlive(), t.getName() + " goes on");
            }
            assertEquals(List.of(), List.copyOf(wrong));
            assertTrue(reads.get() > 100, reads + " reads");
        }
    }

    static long millis(long from, long to) {
        return (to - from) / 1_000_000;
    }

    /** Item 5: once with its links closed, and once with them silent. */
    @Test
    void aLeaderThatIsCutOffDoesNoHarm() throws Exception {
        with("cut off", (servers, e, counter) -> {
            for (boolean silently : new boolean[]{false, true}) {
                servers.whole(e);
                int leader = Servers3.leader(e);
                try (Watching w = new Watching(e, servers.address(leader), true)) {
                    pause(1_000);
                    long from = System.nanoTime();
                    servers.cutOff(leader, silently);
                    while (servers.accepts(leader)) {
                        assertTrue(millis(from, System.nanoTime()) < 10_000, "it goes on listening");
                        pause(20);
                    }
                    long closed = millis(from, System.nanoTime());
                    probe(e);
                    long again = millis(from, System.nanoTime());
                    pause(1_000);
                    long wrote = millis(from, w.lastWrite.get());
                    long read = millis(from, w.lastRead.get());
                    System.out.println("[failover] cut off " + (silently ? "silently" : "") + ": last acknowledged at "
                            + wrote + " ms, last read at " + read + " ms, port closed at " + closed
                            + " ms, writes accepted elsewhere at " + again + " ms");
                    assertTrue(wrote < 500, "it acknowledged a write after " + wrote + " ms");
                    assertTrue(read < 3_500, "it answered a read after " + read + " ms");
                    assertTrue(again < WITHIN_MILLIS, "writes were accepted again after " + again + " ms");
                } finally {
                    servers.heal(leader);
                }
            }
        });
    }

    /**
     * With no write on its way when it is cut off, which reads would wait for, the old leader answers them until its
     * lease ends; and the new one takes no write before that.
     */
    @Test
    void aLeaderThatIsCutOffAnswersReadsUntilItsLeaseEnds() throws Exception {
        try (Servers3 servers = new Servers3(dir); ClientEngine e = connect(servers.all())) {
            assertTrue(e.ddl(Ddl.createTable(PROBE)).committed());
            for (int round = 0; round < 2; round++) {
                servers.whole(e);
                int leader = Servers3.leader(e);
                try (Watching w = new Watching(e, servers.address(leader), false)) {
                    pause(500);
                    long from = System.nanoTime();
                    servers.cutOff(leader, round == 1);
                    long again;
                    try (ClientEngine fresh = connect(servers.others(leader))) {
                        w.counting = fresh;
                        while (w.acknowledged.get() < 1) {
                            assertTrue(millis(from, System.nanoTime()) < WITHIN_MILLIS, "no writes accepted");
                            pause(1);
                        }
                        again = millis(from, System.nanoTime());
                        pause(500);
                        w.counting = null;
                        w.stop.set(true);
                    }
                    long read = millis(from, w.lastRead.get());
                    System.out.println("[failover] cut off with nothing on its way: last read at " + read
                            + " ms, writes accepted elsewhere at " + again + " ms");
                    assertTrue(read > 500 && read < 3_500, "it answered a read last after " + read + " ms");
                } finally {
                    servers.heal(leader);
                }
            }
        }
    }

    /** One that stands still and goes on knows nothing of what came to pass meanwhile. */
    @Test
    void aLeaderThatStandsStillDoesNoHarm() throws Exception {
        with("paused", (servers, e, counter) -> {
            servers.whole(e);
            int leader = Servers3.leader(e);

            try (ClientEngine other = connect(servers.all()); Watching w = new Watching(other, servers.address(leader), true)) {
                pause(1_000);
                long from = System.nanoTime();
                servers.pause(leader, true);
                try (ClientEngine fresh = connect(servers.others(leader))) {
                    probe(fresh);
                    long again = millis(from, System.nanoTime());
                    System.out.println("[failover] paused: writes accepted elsewhere at " + again + " ms");
                    assertTrue(again < WITHIN_MILLIS, "writes were accepted again after " + again + " ms");
                    for (int i = 0; i < 100; i++) {
                        probe(fresh);
                    }
                } finally {
                    servers.pause(leader, false);
                }
                long on = System.nanoTime();
                while (servers.accepts(leader)) {
                    assertTrue(millis(on, System.nanoTime()) < 5_000, "it goes on listening");
                    pause(20);
                }
                probe(e);           // whose link was to the one that stood still
                System.out.println("[failover] went on: port closed and clients with the new leader after "
                        + millis(on, System.nanoTime()) + " ms");
                pause(500);
            }
        });
    }

    static void probe(Engine e) {
        e.run(RunOptions.snapshot(), t -> t.insert("probe", Row.of("probe")));
    }
}
