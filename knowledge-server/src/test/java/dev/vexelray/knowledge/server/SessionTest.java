package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.ScramClient;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Challenge;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Inserted;
import dev.vexelray.knowledge.wire.Leave;
import dev.vexelray.knowledge.wire.Proof;
import dev.vexelray.knowledge.wire.Received;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Welcome;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.Peered;
import dev.vexelray.runtime.link.Peers;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sibarum.atchung.Topic;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a session goes on by another link (slice 7 plan §6.6), message by message: the server's daemon is told what clients
 * said, in an order of the test's choosing, and what it says to each is read. There are no links.
 */
final class SessionTest {

    static final TableDef ITEM = TableDef.builder("item").column("n", ColumnType.INT4).notNull().build();
    static final Duration SOON = Duration.ofSeconds(10);
    static final Peer A = new Peer("clients", 71, "client");
    static final Peer B = new Peer("clients", 72, "client");
    static final Peer C = new Peer("clients", 73, "client");

    @TempDir
    Path dir;

    final SuiteShardWiring wiring = new SuiteShardWiring();
    final SecretEntropy entropy = SecretEntropy.seeded(3);
    Runtimes.Running r;
    Shard shard;

    @BeforeEach
    void open() throws Exception {
        String key = SuiteStarter.hand(new DirectoryFileIO(dir), ShardSettings.defaults());
        try {
            List<String> args = new ArrayList<>(List.of("--suite.shard=" + key,
                    "--accept.clients.address=" + ClientHost.address("local")));
            args.addAll(ClientHost.initAdmin());
            r = Runtimes.of(wiring).hearing(to(Welcome.TOPIC), to(Challenge.TOPIC), to(Began.TOPIC), to(Inserted.TOPIC),
                    to(Ended.TOPIC), to(Refused.TOPIC), to(Done.TOPIC)).launch(args.toArray(String[]::new));
        } finally {
            SuiteStarter.forget(key);
        }
        assertTrue(r.started());
        shard = wiring.shard();
        // Roles made beside the first admin: whichever change comes second is a conflict, and the server must try again.
        for (int i = 0; shard.security().roles().values().stream()
                .noneMatch(role -> shard.password(role.name()).isPresent()); i++) {
            assertTrue(i < 5_000, "the first admin is made");
            shard.secure(new SecurityChange.CreateRole(Role.user("beside" + i)), Role.OWNER);
        }
        assertTrue(shard.ddl(Ddl.createTable(ITEM)).committed());
    }

    @AfterEach
    void close() {
        assertEquals(0, r.stop());
    }

    static <T> Topic<Peered<T>> to(Topic<T> topic) {
        return Peers.to("clients", topic);
    }

    <T> void say(Peer from, Topic<T> topic, T message) {
        r.publish(Peers.from("clients", topic), new Peered<>(from, message));
    }

    /** What was said on {@code topic}, once there are {@code n}: to whom, and what. */
    <T> List<Peered<T>> said(Topic<T> topic, int n) throws Exception {
        List<Peered<T>> all = r.await(to(topic), n, SOON);
        assertEquals(n, all.size(), all.toString());
        return all;
    }

    /** Logs in as the owner, and answers the {@code n}th welcome. */
    Welcome hello(Peer from, long id, byte[] session, int n) throws Exception {
        say(from, Hello.TOPIC, new Hello(id, 30_000, "OWNER", "", session));
        Peered<Welcome> w = said(Welcome.TOPIC, n).getLast();
        assertEquals(from, w.peer());
        assertEquals(id, w.message().id());
        return w.message();
    }

    Insert insert(long id, long txn, int n) {
        return new Insert(id, 30_000, txn, "item", null, Specs.row(ITEM.types(), Row.of(n)));
    }

    List<Integer> rows() {
        List<Integer> all = new ArrayList<>();
        try (Txn t = shard.begin(TxnOptions.snapshot()); RowCursor c = t.scan("item")) {
            while (c.next()) {
                all.add((Integer) c.row().get(0));
            }
        }
        return all;
    }

    /** What it has handled everything before: an answer to a request that needs nothing. */
    void settle(Peer from, long id) throws Exception {
        int before = r.heard(to(Refused.TOPIC)).size();
        say(from, Snapshot.TOPIC, new Snapshot(id, 30_000, 999));
        said(Refused.TOPIC, before + 1);
    }

    @Test
    void whatIsSentAgainIsAnsweredAgainAndNotDoneAgain() throws Exception {
        Welcome first = hello(A, 1, new byte[0], 1);
        assertFalse(first.resumed());
        assertEquals(16, first.session().length);
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        say(A, Insert.TOPIC, insert(3, 1, 10));
        Inserted answer = said(Inserted.TOPIC, 1).getFirst().message();

        // The link is lost; its client has had the answer to 2 only, and sent 4 in vain.
        say(A, Received.TOPIC, new Received(90, 30_000, 3, List.of()));
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.LOST, ""));
        Welcome second = hello(B, 5, first.session(), 2);
        assertTrue(second.resumed());
        assertArrayEquals(first.session(), second.session());
        say(B, Insert.TOPIC, insert(3, 1, 10));
        say(B, Insert.TOPIC, insert(4, 1, 11));
        List<Peered<Inserted>> answers = said(Inserted.TOPIC, 3);
        assertEquals(B, answers.get(1).peer());
        assertEquals(3, answers.get(1).message().id());
        assertArrayEquals(answer.rowId(), answers.get(1).message().rowId(), "the same answer");

        // One that was answered, and whose answer was had, says nothing more: nobody asks.
        say(B, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 7, TxnOptions.snapshot(), null));
        say(B, Commit.TOPIC, Specs.commit(6, 30_000, 1, CommitOptions.none(), new byte[]{1}, false));
        said(Ended.TOPIC, 1);
        assertEquals(1, r.heard(to(Began.TOPIC)).size());
        assertEquals(List.of(10, 11), rows().stream().sorted().toList());

        // A commit's answer is lost with a link of its own: the third gets it again, and it is no duplicate.
        r.publish(LinkState.TOPIC, new LinkState(B.name(), LinkState.LOST, ""));
        assertTrue(hello(C, 7, first.session(), 3).resumed());
        say(C, Commit.TOPIC, Specs.commit(6, 30_000, 1, CommitOptions.none(), new byte[]{1}, false));
        List<Peered<Ended>> ends = said(Ended.TOPIC, 2);
        assertEquals(C, ends.get(1).peer());
        assertEquals(ends.get(0).message(), ends.get(1).message());
        assertEquals(0, shard.openTransactions());
    }

    /** The client gives a link up before the server does, as when a proxy between them drops one side. */
    @Test
    void aSessionIsTakenUpWhileItsOldLinkIsStillThere() throws Exception {
        Welcome first = hello(A, 1, new byte[0], 1);
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        assertTrue(hello(B, 3, first.session(), 2).resumed());
        say(B, Insert.TOPIC, insert(4, 1, 1));
        assertEquals(B, said(Inserted.TOPIC, 1).getFirst().peer());
        // What the old one still brings is late or a copy, and its end is no news.
        say(A, Insert.TOPIC, insert(4, 1, 1));
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.CLOSED, ""));
        say(B, Commit.TOPIC, Specs.commit(5, 30_000, 1, CommitOptions.none(), new byte[]{1}, false));
        assertEquals(B, said(Ended.TOPIC, 1).getFirst().peer());
        assertEquals(List.of(1), rows());
    }

    /**
     * What was sent while the link was down comes before the login. It would be done before what the drop lost, so it is
     * left out: its client sends it all again in order.
     */
    @Test
    void whatComesBeforeTheLoginIsLeftToBeSentAgain() throws Exception {
        Welcome first = hello(A, 1, new byte[0], 1);
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        said(Began.TOPIC, 1);
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.LOST, ""));
        say(B, Commit.TOPIC, Specs.commit(4, 30_000, 1, CommitOptions.none(), new byte[]{1}, false));
        assertTrue(hello(B, 5, first.session(), 2).resumed());
        say(B, Insert.TOPIC, insert(3, 1, 1));
        said(Inserted.TOPIC, 1);
        say(B, Commit.TOPIC, Specs.commit(4, 30_000, 1, CommitOptions.none(), new byte[]{1}, false));
        said(Ended.TOPIC, 1);
        assertEquals(List.of(1), rows(), "the insert was in time");
    }

    /** Nor is it done in a new session, whose client knows nothing of what it would open. */
    @Test
    void norIsItDoneIfTheSessionIsGone() throws Exception {
        say(B, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(4, 30_000, 1, TxnOptions.snapshot(), null));
        assertFalse(hello(B, 5, new byte[16], 1).resumed());
        settle(B, 6);
        assertEquals(0, shard.openTransactions());
    }

    /** The name alone opens nothing: whoever has it must log in as the session's role too. */
    @Test
    void anotherRoleIsNotGivenTheSession() throws Exception {
        assertTrue(shard.secure(new SecurityChange.CreateRole(Role.user("eve")), Role.OWNER).committed());
        assertTrue(shard.secure(new SecurityChange.SetPassword("eve",
                Passwords.verifier("pw".toCharArray(), entropy, Passwords.MIN_ITERATIONS)), Role.OWNER).committed());
        Welcome owner = hello(A, 1, new byte[0], 1);
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        said(Began.TOPIC, 1);
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.LOST, ""));

        ScramClient eve = ScramClient.of(Credentials.password("eve", "pw".toCharArray()));
        ScramClient.Exchange x = eve.start(entropy);
        say(B, Hello.TOPIC, new Hello(1, 30_000, eve.mechanism(), x.first(), owner.session()));
        say(B, Proof.TOPIC, new Proof(2, 30_000, x.respond(said(Challenge.TOPIC, 1).getFirst().message()
                .serverFirst())));
        Welcome w = said(Welcome.TOPIC, 2).getLast().message();
        assertEquals("eve", w.role());
        assertFalse(w.resumed());
        assertFalse(java.util.Arrays.equals(owner.session(), w.session()));
        settle(B, 3);
        assertEquals(1, shard.openTransactions(), "the owner's is still the owner's");
        assertTrue(hello(C, 9, owner.session(), 3).resumed());
    }

    @Test
    void aSessionLeftIsNotGivenBack() throws Exception {
        Welcome first = hello(A, 1, new byte[0], 1);
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        say(A, Leave.TOPIC, new Leave(3, 1_000));
        said(Done.TOPIC, 1);
        assertEquals(0, shard.openTransactions());
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.LOST, ""));
        assertFalse(hello(B, 4, first.session(), 2).resumed());
    }

    /** A client that asks for no name has the session of before: it ends with its link. */
    @Test
    void aSessionWithoutANameEndsWithItsLink() throws Exception {
        assertEquals(null, hello(A, 1, null, 1).session());
        say(A, dev.vexelray.knowledge.wire.Begin.TOPIC, Specs.begin(2, 30_000, 1, TxnOptions.snapshot(), null));
        said(Began.TOPIC, 1);
        r.publish(LinkState.TOPIC, new LinkState(A.name(), LinkState.LOST, ""));
        PriorityLinkTest.until(() -> shard.openTransactions() == 0, "it ended");
    }
}
