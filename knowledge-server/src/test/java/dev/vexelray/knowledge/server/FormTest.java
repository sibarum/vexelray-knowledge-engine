package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.txn.FeedSettings;
import dev.vexelray.knowledge.txn.ReplicaSettings;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sibarum.probe.Level;
import sibarum.probe.Logging;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Item 7 of the slice 7 plan: replicas are formed, and a disk replaced, with the tool and copies of directories, and no
 * acknowledged commit is lost; and everything the tool or a replica refuses.
 */
final class FormTest {

    /** Small files, so that segments are written and logs dropped, and quick elections. */
    static final ShardSettings SETTINGS = ShardSettings.defaults()
            .with(new StoreConfig(new LogConfig(8 << 10, 1 << 20), 16 << 10, 1024, 3, 2.0, 6))
            .with(new FeedSettings(0, 100))
            .with(new ReplicaSettings(300_000, 8, 32 << 10, 30, 300, 600, 1_000));

    @TempDir
    Path temp;

    static FileIO files(Path dir) {
        try {
            return new DirectoryFileIO(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static String tool(String which, Path dir, String... more) throws Exception {
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        ReplicaTool.apply(Stream.concat(Stream.of("--replicas=" + which, "--knowledge.dir=" + dir), Stream.of(more))
                .toArray(String[]::new), new PrintStream(said, true));
        return said.toString();
    }

    static String refused(String which, Path dir, String... more) {
        return assertThrows(ReplicaTool.Refused.class, () -> tool(which, dir, more)).getMessage();
    }

    /** The line that {@code show} gives to be carried to {@code form}. */
    static String shown(Path dir) throws Exception {
        return tool("show", dir).lines().filter(l -> l.startsWith("--of=")).findFirst().orElseThrow();
    }

    static void copy(Path from, Path to) throws IOException {
        wipe(to);
        Files.createDirectories(to);
        try (Stream<Path> files = Files.list(from)) {
            for (Path f : files.toList()) {
                Files.copy(f, to.resolve(f.getFileName()));
            }
        }
    }

    /** What is in a directory but the lock. */
    static List<String> names(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).filter(f -> !f.equals("LOCK")).toList();
        }
    }

    static void wipe(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.toList()) {
                    Files.delete(f);
                }
            }
        }
    }

    /** Copies the directory formed to all three, each with its number. */
    void spread(Path formed, String cluster) throws Exception {
        for (int n : Replicas3.MEMBERS) {
            copy(formed, temp.resolve(cluster + n));
            tool("adopt", temp.resolve(cluster + n), "--self=" + n);
        }
    }

    void single(Path dir, int items) throws Exception {
        try (Engine e = ShardEngine.open(files(dir), SETTINGS, new LocalDriver())) {
            e.ddl(Ddl.createTable(Replicas3.ITEM));
            for (int i = 0; i < items; i++) {
                try (Txn t = e.begin(TxnOptions.snapshot())) {
                    t.insert("item", Row.of("single" + i));
                    assertTrue(t.commit(CommitOptions.none()).committed());
                }
            }
        }
    }

    @Test
    void aSingleNodeIsFormedIntoThreeAndALostDiskIsReplaced() throws Exception {
        TreeSet<String> all = new TreeSet<>();
        Path one = temp.resolve("one");
        single(one, 40);
        for (int i = 0; i < 40; i++) {
            all.add("single" + i);
        }
        assertTrue(tool("form", one, "--members=1,2,3").contains("--replicas=adopt"));
        spread(one, "a");
        IntFunction<FileIO> dirs = n -> files(temp.resolve("a" + n));
        try (Replicas3 r = new Replicas3(dirs, n -> SETTINGS).launchAll()) {
            assertEquals(all, r.items(leads(r)));
            // Replica 2 misses what the other two then commit.
            assertEquals(0, r.stop(2));
            for (int i = 0; i < 40; i++) {
                r.put("without2-" + i);
                all.add("without2-" + i);
            }
            assertEquals(all, r.items(leads(r)));
        }
        // Replica 3's disk is lost, and it is started on a new one.
        copy(temp.resolve("a3"), temp.resolve("old3"));
        wipe(temp.resolve("a3"));
        String why = said(assertThrows(AssertionError.class, () -> new Replicas3(dirs, n -> SETTINGS).launch(3)));
        assertTrue(why.contains("its directory is empty") && why.contains("--replicas=form"), why);
        assertEquals(List.of(), names(temp.resolve("a3")), "and it made no store there");

        // Formed again from what is left: from the one that has everything, and not from the other.
        Path a1 = temp.resolve("a1");
        Path a2 = temp.resolve("a2");
        assertTrue(refused("form", a1, "--members=1,2,3").contains("only 1 of the 3 old replicas"));
        assertTrue(refused("form", a2, "--members=1,2,3").contains("only 1 of the 3 old replicas"));
        assertTrue(refused("form", a2, "--members=1,2,3", shown(a1)).contains("replica 1 is further along"));
        assertTrue(refused("form", temp.resolve("a3"), "--members=1,2,3", shown(a1), shown(a2))
                .contains("holds no store"));
        tool("form", a1, "--members=1,2,3", shown(a2));
        spread(a1, "b");
        IntFunction<FileIO> anew = n -> files(temp.resolve("b" + n));
        try (Replicas3 r = new Replicas3(anew, n -> SETTINGS); Logging.Capture log = Logging.capture()) {
            r.launchAll();
            assertEquals(all, r.items(leads(r)), "every commit that was acknowledged");
            r.put("after");
            all.add("after");
            assertEquals(all, r.items(leads(r)));
            // The machine that was replaced is switched on again, with its old disk.
            r.stop(3);
            copy(temp.resolve("old3"), temp.resolve("b3"));
            assertTrue(r.launch(3).started());
            LoggedTest.line(log, Level.ERROR, 10_000, "a replica 3 of another forming", "--replicas=form");
            assertEquals(all, r.items(leads(r)));
        }
    }

    /** A replica that was down while the others dropped the log it lacks is sent a copy, and goes on from that. */
    @Test
    void aReplicaThatWasDownForLongCatchesUpFromACopy() throws Exception {
        Path one = temp.resolve("one");
        single(one, 5);
        tool("form", one, "--members=1,2,3");
        spread(one, "a");
        try (Replicas3 r = new Replicas3(n -> files(temp.resolve("a" + n)), n -> SETTINGS);
             Logging.Capture log = Logging.capture()) {
            r.launchAll();
            leads(r);
            int down = leads(r) == 3 ? 2 : 3;
            assertEquals(0, r.stop(down));
            String filler = "x".repeat(900);
            for (int i = 0; i < 200; i++) {
                r.put("down" + i + filler);
            }
            int leader = leads(r);
            assertTrue(r.launch(down).started());
            // It is sent the copy, and is started again to go on from it.
            LoggedTest.line(log, Level.WARN, 10_000, "replica " + down + " lacks more than the log still has",
                    "knowledge.replica.keep");
            LoggedTest.line(log, Level.WARN, 10_000, "has taken the place of this one's store");
            r.stop(down);
            assertTrue(r.launch(down).started());
            long until = System.nanoTime() + 10_000_000_000L;
            int copies = 1;
            while (r.shard(down).replication().applied() < r.shard(leader).replication().applied()) {
                // With so short a log, the leader may drop more of it before the first copy is in use: then it is sent
                // another, and is started again once more, as its server would.
                if (log.records().stream().filter(e -> e.message().contains("has taken the place of this one's store"))
                        .count() > copies) {
                    copies++;
                    r.stop(down);
                    assertTrue(r.launch(down).started());
                }
                assertTrue(System.nanoTime() < until, r.shard(down).replication() + " of "
                        + r.shard(leader).replication());
                Thread.sleep(5);
            }
            // It holds what the others do: it leads, and shows it.
            r.elect(down, 10_000);
            assertEquals(205, r.items(down).size());
        }
    }

    private static int leads(Replicas3 r) throws InterruptedException {
        long until = System.nanoTime() + 10_000_000_000L;
        while (true) {
            for (int n : r.running.keySet()) {
                if (r.shard(n).leads()) {
                    return n;
                }
            }
            assertTrue(System.nanoTime() < until, "nobody leads");
            Thread.sleep(2);
        }
    }

    /** What an exception and its causes say. */
    static String said(Throwable e) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append('\n');
        }
        return all.toString();
    }

    @Test
    void whatTheToolRefuses() throws Exception {
        Path none = Files.createDirectory(temp.resolve("none"));
        assertTrue(refused("show", none).contains("holds no store"));
        assertTrue(refused("show", temp.resolve("not-there")).contains("is not a directory"));
        assertFalse(Files.exists(temp.resolve("not-there")), "nothing was made by looking");
        assertTrue(refused("adopt", none, "--self=1").contains("holds no store"));
        assertTrue(refused("form", none, "--members=1,2,3").contains("--new"));
        assertTrue(refused("grow", none).contains("none of show, form and adopt"));
        assertTrue(assertThrows(ReplicaTool.Refused.class, () -> ReplicaTool.apply(new String[]{"--replicas=show"},
                System.out)).getMessage().contains("--knowledge.dir="));

        Path one = temp.resolve("one");
        single(one, 3);
        assertTrue(tool("show", one).contains("never formed"));
        assertTrue(refused("adopt", one, "--self=1").contains("was never formed"));
        assertTrue(refused("adopt", one).contains("--self=<number>"));
        assertTrue(refused("form", one).contains("--members=1,2,3"));
        assertTrue(refused("form", one, "--members=1,2,3", "--new").contains("holds a store"));
        assertTrue(refused("form", one, "--members=1,2,2").contains("not a list of different numbers"));
        assertTrue(refused("form", one, "--members=0,1").contains("not a list of different numbers"));
        assertTrue(refused("form", one, "--members=1,2,3", "--accept-los").contains("not an option"));
        assertTrue(refused("form", one, "--members=1,2,3", "--of=what").contains("not what --replicas=show prints"));

        // While a server holds the directory, the tool does not touch it.
        try (Closeable held = new DirectoryFileIO(one).lock()) {
            assertTrue(assertThrows(IOException.class, () -> tool("show", one)).getMessage().contains("in use"));
        }

        assertTrue(tool("form", one, "--members=1,2").contains("Two replicas write only while both run"));
        assertTrue(tool("show", one).contains("not told its number yet"));
        // Formed and not adopted: it is not known which of the old ones it is.
        assertTrue(refused("form", one, "--members=1,2,3").contains("never told its number"));
        Path two = temp.resolve("two");
        copy(one, two);
        assertTrue(refused("adopt", one, "--self=3").contains("not one of replicas 1,2"));
        assertTrue(refused("adopt", one, "--self=x").contains("not one of replicas 1,2"));
        tool("adopt", one, "--self=1");
        assertTrue(tool("adopt", one, "--self=1").contains("already"));
        assertTrue(refused("adopt", one, "--self=2").contains("is replica 1 of 1,2 already"));
        String mine = shown(one);
        String twin = shown(one).replaceFirst("/(\\d+)$", "/99");
        assertTrue(refused("form", one, "--members=1,2,3", twin).contains("two different directories"));
        String other = mine.replaceFirst("=[^/]*", "=" + java.util.UUID.randomUUID());
        assertTrue(refused("form", one, "--members=1,2,3", other).contains("of another forming"));
        // Its own line counts once.
        assertTrue(refused("form", one, "--members=1,2,3", mine).contains("only 1 of the 2"));

        String loss = tool("form", one, "--members=1", "--accept-loss");
        assertTrue(loss.contains("commits may be lost") && loss.contains("only 1 of the 2"), loss);
        assertTrue(tool("show", one).contains("replica 1 of 1"));
        try (Engine e = ShardEngine.open(files(one), SETTINGS, new LocalDriver());
             Txn t = e.begin(TxnOptions.snapshot()); var c = t.scan("item")) {
            assertTrue(c.next(), "it runs alone again");
        }
    }

    /** A new database may begin as three, and the program says how it went by its status. */
    @Test
    void aNewDatabaseIsFormedFromNothing() throws Exception {
        Path fresh = temp.resolve("fresh");
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String[] args = {"--replicas=form", "--members=1,2,3", "--knowledge.dir=" + fresh};
        assertTrue(ReplicaTool.asked(args));
        assertFalse(ReplicaTool.asked(new String[]{"--knowledge.dir=" + fresh}));
        assertEquals(2, ReplicaTool.run(args, System.out, new PrintStream(err, true)));
        assertTrue(err.toString().startsWith("refused: "), err.toString());
        tool("form", fresh, "--members=1,2,3", "--new");
        spread(fresh, "a");
        // As servers do, each listens where clients must log in, and each is given the first admin's password.
        int[] ports = {0, LoggedTest.freePort(), LoggedTest.freePort(), LoggedTest.freePort()};
        Replicas3 r = new Replicas3(n -> files(temp.resolve("a" + n)), n -> SETTINGS);
        r.more = n -> List.of("--accept.clients.address=tcp:127.0.0.1:" + ports[n],
                "--knowledge.auth.init.file=" + temp.resolve("admin" + n), "--knowledge.auth.init.consume=true",
                "--knowledge.auth.iterations=4096");
        for (int n : Replicas3.MEMBERS) {
            Files.writeString(temp.resolve("admin" + n), "ada\ncorrect horse battery\n");
        }
        try (r) {
            r.launchAll();
            r.engine(leads(r)).ddl(Ddl.createTable(Replicas3.ITEM));
            r.put("first");
            assertEquals(List.of("first"), List.copyOf(r.items(leads(r))));
            long until = System.nanoTime() + 10_000_000_000L;
            for (int n : Replicas3.MEMBERS) {
                while (Files.exists(temp.resolve("admin" + n))) {
                    assertTrue(System.nanoTime() < until, "replica " + n + " leaves the password lying about");
                    Thread.sleep(5);
                }
            }
            int leader = leads(r);
            for (int n : Replicas3.MEMBERS) {
                String at = "tcp:127.0.0.1:" + ports[n];
                Credentials ada = Credentials.password("ada", "correct horse battery".toCharArray());
                if (n == leader) {
                    try (Engine e = KnowledgeClient.connect(at, ada)) {
                        assertEquals(3, e.replicas().list().size());
                    }
                } else {
                    // The port of one that follows is closed (N-13).
                    assertThrows(java.net.ConnectException.class, () -> new java.net.Socket("127.0.0.1", ports[n]).close());
                }
            }
            // Given them all, a client finds the one that leads by itself.
            String all = String.join(",", Replicas3.MEMBERS.stream().map(n -> "tcp:127.0.0.1:" + ports[n]).toList());
            try (Engine e = KnowledgeClient.connect(all, Credentials.password("ada",
                    "correct horse battery".toCharArray()))) {
                assertEquals(3, e.replicas().list().size());
            }
        }
        // One that has its admin in the store needs no file to start with.
        r.more = n -> List.of("--accept.clients.address=tcp:127.0.0.1:" + ports[n]);
        try (r) {
            r.launchAll();
            leads(r);
        }
    }
}
