package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.time.PhysicalClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Three replicas with a thread for each of their steps, in real time, whose leader is cut off again and again while clients
 * commit: what {@link ClusterTest}, on one thread, cannot see is a lock taken in the wrong order or a race.
 */
final class ReplicaThreadsTest {

    static final int CLIENTS = 6;

    @Test
    @Timeout(60)
    void stepsClientsAndElectionsAtOnce() throws Exception {
        ClusterTest.Start start = ClusterTest.Start.make();
        List<Integer> members = List.of(1, 2, 3);
        Map<Integer, BlockingQueue<PeerMessage>> inboxes = new HashMap<>();
        members.forEach(m -> inboxes.put(m, new LinkedBlockingQueue<>()));
        long began = System.nanoTime();
        AtomicLong cut = new AtomicLong();
        AtomicLong ended = new AtomicLong();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        ShardSettings settings = ShardSettings.defaults().withWait(200)
                .with((PhysicalClock) () -> ClusterTest.T0 + (System.nanoTime() - began) / 1_000)
                .with(new ReplicaSettings(300_000, 4, 1 << 20, 20, 100, 200));
        List<Shard> shards = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int m : members) {
            Map<String, Boolean> woken = new ConcurrentHashMap<>();
            Shard s = Shard.openReplica(start.disk(members, m), settings, name -> woken.put(name, true), msg -> {
                if (msg.from() != cut.get() && msg.to() != cut.get()) {
                    inboxes.get(msg.to()).add(msg);
                }
            }, () -> (System.nanoTime() - began) / 1_000_000, m);
            shards.add(s);
            threads.add(thread("replicator " + m, failed, ended, () -> {
                long wait = s.replicateAt() - (System.nanoTime() - began) / 1_000_000;
                PeerMessage first = inboxes.get(m).poll(Math.clamp(wait, 0, 50), TimeUnit.MILLISECONDS);
                List<PeerMessage> heard = new ArrayList<>();
                if (first != null) {
                    heard.add(first);
                    inboxes.get(m).drainTo(heard);
                }
                assertTrue(s.replicate(heard), "nobody is far enough behind for a copy");
            }));
            for (Step step : s.steps()) {
                threads.add(thread(step.name() + " " + m, failed, ended, () -> {
                    if (woken.remove(step.name()) == null) {
                        Thread.sleep(0, 200_000);
                    } else if (step.step()) {
                        woken.put(step.name(), true);
                    }
                }));
            }
        }
        Map<Long, Integer> done = new ConcurrentHashMap<>();
        AtomicLong works = new AtomicLong();
        for (int c = 0; c < CLIENTS; c++) {
            int counter = c % 2;
            long[] work = {works.incrementAndGet()};
            threads.add(thread("client " + c, failed, ended, () -> {
                Shard at = shards.stream().filter(Shard::leads).findAny().orElse(null);
                if (at == null) {
                    Thread.sleep(2);
                    return;
                }
                byte[] key = ByteBuffer.allocate(8).putLong(work[0]).array();
                Id id = start.counters().get(counter);
                try (Txn t = at.begin(TxnOptions.snapshot())) {
                    t.update("counter", id, Row.of((Long) t.get("counter", id).orElseThrow().get(0) + 1));
                    Outcome o = t.commit(CommitOptions.idempotencyKey(key));
                    if (o.committed() || o instanceof Outcome.Duplicate d && d.original().committed()) {
                        done.put(work[0], counter);
                    }
                    work[0] = works.incrementAndGet();      // a conflict's key is spent
                } catch (EngineException e) {
                    Thread.sleep(1);                        // refused, or in doubt: the same key again
                }
            }));
        }
        threads.forEach(Thread::start);
        for (int i = 0; i < 6; i++) {
            Thread.sleep(500);
            for (int m : members) {
                if (shards.get(m - 1).leads()) {
                    cut.set(m);
                }
            }
            Thread.sleep(700);
            cut.set(0);
        }
        Thread.sleep(1_000);
        int before = done.size();
        Thread.sleep(500);
        assertNull(failed.get(), () -> trace(failed.get()));
        assertTrue(done.size() > before, "it works again: " + done.size() + " done");
        Shard leader = shards.stream().filter(Shard::leads).findAny().orElseThrow();
        ended.set(1);
        for (Thread t : threads) {
            if (t.getName().startsWith("client")) {
                t.join();
            }
        }
        List<Long> counts = new ArrayList<>();
        try (Txn t = leader.begin(TxnOptions.snapshot())) {
            for (int c = 0; c < 2; c++) {
                counts.add((Long) t.get("counter", start.counters().get(c)).orElseThrow().get(0));
            }
        }
        ended.set(2);
        for (Thread t : threads) {
            t.join();
        }
        assertNull(failed.get(), () -> trace(failed.get()));
        for (int c = 0; c < 2; c++) {
            int counter = c;
            long acknowledged = done.values().stream().filter(x -> x == counter).count();
            // At most one a client is in doubt still, never asked about again.
            assertTrue(counts.get(c) >= acknowledged && counts.get(c) <= acknowledged + CLIENTS,
                    "counter " + c + " is at " + counts.get(c) + " after " + acknowledged + " acknowledged");
        }
        long terms = shards.stream().mapToLong(s -> s.replica.term()).max().orElseThrow();
        System.out.println("ReplicaThreadsTest: " + done.size() + " commits acknowledged, " + terms + " terms");
        assertTrue(terms >= 5, terms + " terms");
        assertEquals(true, done.size() > 100, done.size() + " commits");
        for (Shard s : shards) {
            s.close();
        }
    }

    interface Turn {
        void take() throws Exception;
    }

    private static Thread thread(String name, AtomicReference<Throwable> failed, AtomicLong ended, Turn turn) {
        int until = name.startsWith("client") ? 1 : 2;
        Thread t = new Thread(() -> {
            try {
                while (ended.get() < until && failed.get() == null) {
                    turn.take();
                }
            } catch (Throwable e) {
                failed.compareAndSet(null, new AssertionError(name + ": " + e, e));
            }
        }, name);
        t.setDaemon(true);
        return t;
    }

    private static String trace(Throwable t) {
        java.io.StringWriter w = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(w));
        return w.toString();
    }
}
