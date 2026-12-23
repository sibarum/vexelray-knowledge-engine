package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.runtime.Replicator;
import dev.vexelray.knowledge.runtime.ShardStatus;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.store.Replicas;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.time.ManualClock;
import dev.vexelray.knowledge.txn.Replication;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.wire.PeerChallenge;
import dev.vexelray.knowledge.wire.PeerPong;
import dev.vexelray.knowledge.wire.PeerStandNow;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.Peered;
import dev.vexelray.runtime.link.Peers;
import dev.vexelray.runtime.link.Runtimes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

/**
 * Three {@link SuiteShard} runtimes in this JVM, the replicas of one shard, linked as three servers are: each accepts
 * those with higher numbers and connects to those with lower ones, over in-VM links with a key.
 */
final class Replicas3 implements AutoCloseable {

    static final List<Integer> MEMBERS = List.of(1, 2, 3);
    private static final AtomicLong NEXT = new AtomicLong();
    static final Path KEY = key("0123456789abcdef0123456789abcdef");

    final String name = "knowledge-replicas-" + ProcessHandle.current().pid() + "-" + NEXT.incrementAndGet();
    final IntFunction<FileIO> files;
    final IntFunction<ShardSettings> settings;
    /** The runtimes that run, by number. */
    final TreeMap<Integer, Running> running = new TreeMap<>();
    /** Where each accepts the others. */
    IntFunction<String> listens = this::address;
    /** What else each is started with. */
    IntFunction<List<String>> more = n -> List.of();
    /** The key file of each; one test gives one of them another. */
    IntFunction<Path> keys = n -> KEY;

    record Running(SuiteShardWiring wiring, Runtimes.Running host) {
        Shard shard() {
            return wiring.shard();
        }
    }

    Replicas3(IntFunction<FileIO> files, IntFunction<ShardSettings> settings) {
        this.files = files;
        this.settings = settings;
    }

    static Path key(String text) {
        try {
            Path f = Files.createTempFile("knowledge-replica-key", ".txt");
            f.toFile().deleteOnExit();
            return Files.writeString(f, text + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Makes {@code others} copies of the closed store in {@code first}, each with its number. */
    static void form(FileIO first, List<FileIO> others) throws IOException {
        UUID forming = UUID.randomUUID();
        for (int i = 0; i < others.size(); i++) {
            for (String name : first.list()) {
                try (AppendFile f = others.get(i).create(name)) {
                    f.append(first.readAll(name));
                    f.force();
                }
            }
            others.get(i).syncDirectory();
            VersionStore.form(others.get(i), new Replicas(forming, MEMBERS, i + 2));
        }
        VersionStore.form(first, new Replicas(forming, MEMBERS, 1));
    }

    /** Where clients find whichever of them leads. */
    String clients() {
        return String.join(",", MEMBERS.stream().map(n -> "local:" + name + "-clients-" + n).toList());
    }

    String address(int n) {
        return "local:" + name + "-" + n;
    }

    /** Where replica {@code n} looks for replica {@code m}; a test may lead it another way. */
    IntBinaryFunction ways = (n, m) -> address(m);

    interface IntBinaryFunction {
        String apply(int n, int m);
    }

    /** Starts replica {@code n}; its runtime may refuse to. */
    Runtimes.Running launch(int n) {
        SuiteShardWiring wiring = new SuiteShardWiring();
        String key = SuiteStarter.hand(files.apply(n), settings.apply(n));
        List<String> below = new ArrayList<>();
        for (int m = 1; m < n; m++) {
            below.add(ways.apply(n, m));
        }
        try {
            List<String> args = new ArrayList<>(List.of("--suite.shard=" + key,
                    "--accept.clients.address=local:" + name + "-clients-" + n,
                    "--accept.peers.address=" + listens.apply(n),
                    "--connect.below.addresses=" + String.join(",", below), "--connect.below.backoff=500ms",
                    "--knowledge.replica.key.file=" + keys.apply(n)));
            for (String a : more.apply(n)) {
                args.removeIf(b -> b.startsWith(a.substring(0, a.indexOf('=') + 1)));
                args.add(a);
            }
            Runtimes.Running r = Runtimes.of(wiring).hearing(LinkState.TOPIC, ShardStatus.TOPIC,
                    Peers.to(Replicator.PEERS, Refused.TOPIC), Peers.to("clients", Refused.TOPIC),
                    Peers.to("clients", PeerPong.TOPIC),
                    Peers.to("clients", PeerChallenge.TOPIC)).launch(
                    args.toArray(String[]::new));
            if (r.started()) {
                running.put(n, new Running(wiring, r));
            }
            return r;
        } finally {
            SuiteStarter.forget(key);
        }
    }

    Replicas3 launchAll() throws IOException {
        for (int n : MEMBERS) {
            if (!launch(n).started()) {
                throw new IOException("replica " + n + " did not start");
            }
        }
        return this;
    }

    /** Stops replica {@code n} and returns its status. */
    int stop(int n) {
        return running.remove(n).host.stop();
    }

    Shard shard(int n) {
        return running.get(n).shard();
    }

    /** The number of the replica that leads and serves; waits for one. */
    int leader(long withinMillis) throws InterruptedException {
        long until = System.nanoTime() + withinMillis * 1_000_000;
        do {
            for (var e : running.entrySet()) {
                Replication r = e.getValue().shard().replication();
                if (r.leads() && r.last() > 0) {
                    return e.getKey();
                }
            }
            Thread.sleep(2);
        } while (System.nanoTime() < until);
        throw new AssertionError("no replica leads after " + withinMillis + " ms: "
                + running.values().stream().map(r -> r.shard().replication().toString()).toList());
    }

    /**
     * Has replica {@code n} ask for votes now, as a leader does that hands over to it, rather than once it has heard
     * none for long enough: so that a suite may have elections that take seconds, which no slow moment sets off, and
     * not wait for the first.
     */
    void elect(int n, long withinMillis) throws InterruptedException {
        long until = System.nanoTime() + withinMillis * 1_000_000;
        Running at = running.get(n);
        while (!at.shard().replication().elected()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("replica " + n + " was not elected: " + at.shard().replication());
            }
            long term = at.shard().replication().term();
            // As a leader that hands over does: one that lacks a record gets no vote, and nobody stands again for long.
            long last = at.shard().replication().last();
            if (running.values().stream().map(o -> o.shard().replication()).anyMatch(o -> o.elected()
                    && (o.term() != term || o.last() != last))) {
                Thread.sleep(1);
                continue;
            }
            for (LinkState s : at.host().heard(LinkState.TOPIC)) {
                int dash = s.runtime().lastIndexOf('-');
                String end = dash < 0 ? "" : s.runtime().substring(0, dash);
                if (!s.state().equals(LinkState.CONNECTED) || !end.equals(Replicator.PEERS)
                        && !end.equals(Replicator.BELOW)) {
                    continue;
                }
                int link = Integer.parseInt(s.runtime().substring(dash + 1));
                Peer by = end.equals(Replicator.BELOW) ? Peer.at(end, link) : new Peer(end, link, "suite-shard");
                for (int from : MEMBERS) {
                    at.host().publish(Peers.from(end, PeerStandNow.TOPIC), new Peered<>(by,
                            new PeerStandNow(0, from, n, term)));
                }
            }
            Thread.sleep(5);
        }
        while (!at.shard().leads()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("replica " + n + " does not lead: " + at.shard().replication());
            }
            if (at.shard().settings().clock() instanceof ManualClock c) {
                c.advance(5_000);               // nobody else moves it, and the last lease ends by it
            }
            Thread.sleep(1);
        }
    }

    ShardEngine engine(int n) {
        return new ShardEngine(shard(n));
    }

    /** A new cluster in {@code files}, with the table {@link #ITEM}. */
    static Replicas3 begun(IntFunction<FileIO> files, IntFunction<ShardSettings> settings) throws Exception {
        try (Engine e = ShardEngine.open(files.apply(1), settings.apply(1), new LocalDriver())) {
            e.ddl(Ddl.createTable(ITEM));
        }
        form(files.apply(1), List.of(files.apply(2), files.apply(3)));
        return new Replicas3(files, settings);
    }

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();

    /** Commits an item at whichever replica leads, trying until one takes it. */
    void put(String name) throws InterruptedException {
        long until = System.nanoTime() + 30_000_000_000L;
        String last = "nobody led";
        while (true) {
            for (int n : List.copyOf(running.keySet())) {
                if (!shard(n).leads()) {
                    continue;
                }
                try (Txn t = engine(n).begin(TxnOptions.snapshot())) {
                    t.insert("item", Row.of(name));
                    Outcome o = t.commit(CommitOptions.none());
                    if (o.committed()) {
                        return;
                    }
                    last = "replica " + n + ": " + o;
                } catch (EngineException e) {
                    last = "replica " + n + ": " + e;       // it leads no more: the next one, or this one again
                }
            }
            if (System.nanoTime() > until) {
                throw new AssertionError("nobody took " + name + "; the last answer was from " + last);
            }
            Thread.sleep(1);
        }
    }

    /** The items' names, as replica {@code n}, which leads, reads them. */
    Set<String> items(int n) {
        Set<String> names = new TreeSet<>();
        try (Txn t = engine(n).begin(TxnOptions.snapshot()); RowCursor c = t.scan("item")) {
            while (c.next()) {
                names.add((String) c.row().get(0));
            }
        }
        return names;
    }

    @Override
    public void close() {
        List<Integer> bad = new ArrayList<>();
        for (int n : List.copyOf(running.descendingKeySet())) {
            if (stop(n) != 0) {
                bad.add(n);
            }
        }
        if (!bad.isEmpty()) {
            throw new AssertionError("replicas " + bad + " did not close in order");
        }
    }
}
