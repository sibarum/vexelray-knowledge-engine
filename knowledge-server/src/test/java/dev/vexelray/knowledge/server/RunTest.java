package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RunOptions;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Engine.run} (slice 7 plan N-10): threads count up one row together, each count a transaction. Whatever happens
 * to them, the row ends at the number of runs that returned: each applied once, and none that failed.
 */
final class RunTest {

    static final TableDef ITEM = TableDef.builder("counter").column("n", ColumnType.INT4).notNull()
            .uniqueIndex("counter_n", "n").build();

    @TempDir
    Path dir;

    static Id counter(Engine e) {
        assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
        return e.run(RunOptions.snapshot(), t -> t.insert("counter", Row.of(0)));
    }

    static int up(Txn t, Id counter) {
        int n = (Integer) t.get("counter", counter).orElseThrow().get(0) + 1;
        t.update("counter", counter, Row.of(n));
        return n;
    }

    static int value(Engine e, Id counter) {
        return e.run(RunOptions.snapshot(), t -> (Integer) t.get("counter", counter).orElseThrow().get(0));
    }

    /** Threads that count until told to stop. */
    static final class Counting {
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();
        final AtomicBoolean stop = new AtomicBoolean();
        final ConcurrentLinkedQueue<Throwable> failed = new ConcurrentLinkedQueue<>();
        final List<Thread> threads = new ArrayList<>();

        Counting(Engine e, Id counter, int threads) {
            for (int i = 0; i < threads; i++) {
                this.threads.add(Thread.ofPlatform().name("counting-" + i).start(() -> {
                    while (!stop.get()) {
                        try {
                            e.run(RunOptions.snapshot(), t -> {
                                runs.incrementAndGet();
                                return up(t, counter);
                            });
                            done.incrementAndGet();
                        } catch (Throwable x) {
                            failed.add(x);
                            return;
                        }
                    }
                }));
            }
        }

        /** Waits until {@code more} have been counted from now. */
        void more(int more) throws InterruptedException {
            int from = done.get();
            PriorityLinkTest.until(() -> done.get() >= from + more || !failed.isEmpty(), "counting goes on");
        }

        void stop(Engine e, Id counter, String what) throws InterruptedException {
            stop.set(true);
            for (Thread t : threads) {
                t.join(90_000);
            }
            assertEquals(List.of(), List.copyOf(failed));
            System.out.println("[run] " + what + ": " + done.get() + " counted in " + runs.get() + " runs");
            assertEquals(done.get(), value(e, counter));
            assertTrue(runs.get() > done.get(), "some ran again");
        }
    }

    @Test
    void conflictsAreRunAgain() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            Id counter = counter(e);
            Counting over = new Counting(e, counter, 4);
            over.more(200);
            over.stop(e, counter, "over a link, conflicts");
            // And in the engine's own process.
            Engine in = new ShardEngine(l.server().shard());
            int before = value(in, counter);
            Counting inside = new Counting(in, counter, 4);
            inside.more(200);
            inside.done.addAndGet(before);
            inside.runs.addAndGet(before);
            inside.stop(in, counter, "in process, conflicts");
        }
    }

    /** Each cut ends every session, so transactions are lost at any point, and commits after they were sent. */
    @Test
    void lostSessionsAndLostAnswersAreRunAgainOrSettled() throws Exception {
        Random random = new Random();
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                    "tcp:127.0.0.1:" + port, relay.address(), "--knowledge.session.resume=0s");
            try (ClientEngine e = l.engine()) {
                Id counter = counter(e);
                Counting c = new Counting(e, counter, 4);
                for (int cut = 0; cut < 20; cut++) {
                    c.more(10);
                    relay.cutAfter(random.nextBoolean(), random.nextInt(3_000));
                    int now = cut;
                    PriorityLinkTest.until(() -> relay.accepted() > now + 1 && relay.carrying(), "back after " + cut);
                }
                c.stop(e, counter, "20 cuts, each the end of its session");
                assertTrue(e.link().settles() > 0, "an answer was lost at least once");
            }
        }
    }

    /** The server stops and starts again on the same store, with its clients' transactions wherever they are. */
    @Test
    void aServerStartedAgainIsWaitedFor() throws Exception {
        int port = ClientHost.freePort();
        Runtimes.Running server = serve(port);
        try (ClientEngine e = KnowledgeClient.connect("tcp:127.0.0.1:" + port, ClientHost.credentials("tcp:"))) {
            Id counter = counter(e);
            Counting c = new Counting(e, counter, 4);
            for (int i = 0; i < 5; i++) {
                c.more(20);
                assertEquals(0, server.stop());
                server = serve(port);
            }
            c.more(20);
            c.stop(e, counter, "5 restarts");
            assertTrue(e.link().session() >= 5, "each began a new session");
        } finally {
            assertEquals(0, server.stop());
        }
    }

    private Runtimes.Running serve(int port) throws Exception {
        String key = SuiteStarter.hand(new DirectoryFileIO(dir), ShardSettings.defaults());
        try {
            List<String> args = new ArrayList<>(List.of("--suite.shard=" + key,
                    "--accept.clients.address=tcp:127.0.0.1:" + port));
            args.addAll(ClientHost.initAdmin());
            Runtimes.Running r = Runtimes.of(new SuiteShardWiring()).launch(args.toArray(String[]::new));
            assertTrue(r.started());
            return r;
        } finally {
            SuiteStarter.forget(key);
        }
    }

    @Test
    void whatWillNotPassIsNotRunAgain() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            Id counter = counter(e);
            AtomicInteger runs = new AtomicInteger();
            WriteRefused twice = assertThrows(WriteRefused.class, () -> e.run(RunOptions.snapshot(), t -> {
                runs.incrementAndGet();
                return t.insert("counter", Row.of(0));
            }));
            assertTrue(twice.outcome() instanceof Outcome.ConstraintViolated, twice.toString());
            assertEquals(1, runs.get());

            IllegalStateException own = new IllegalStateException("the application's");
            assertSame(own, assertThrows(IllegalStateException.class, () -> e.run(RunOptions.snapshot(), t -> {
                up(t, counter);
                throw own;
            })));
            assertEquals(0, value(e, counter));

            // Claimed for longer than it may try.
            runs.set(0);
            try (Txn p = e.begin(TxnOptions.snapshot().withPriority(Claim.table("counter")))) {
                long from = System.nanoTime();
                EngineException late = assertThrows(EngineException.class,
                        () -> e.run(RunOptions.snapshot().within(Duration.ofMillis(300)), t -> {
                            runs.incrementAndGet();
                            return up(t, counter);
                        }));
                long took = (System.nanoTime() - from) / 1_000_000;
                assertTrue(late.getMessage().contains("not committed within 300 ms, in " + runs.get() + " attempts"),
                        late.getMessage());
                assertTrue(late.getMessage().contains("claimed by a priority transaction"), late.getMessage());
                assertTrue(took >= 300 && took < 3_000, took + " ms");
                assertTrue(runs.get() > 2 && runs.get() < 100, runs.get() + " runs");
            }
            assertEquals(1, (int) e.<Integer>run(RunOptions.snapshot(), t -> up(t, counter)));
            assertEquals(0, l.server().shard().openTransactions());
        }
    }
}
