package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.Tokens;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Listening;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W4: a session logs in before anything runs (A-8). Over TCP, a wrong password and an unknown role are refused
 * alike; the owner is let in only over an in-VM link (A-12); a token logs in as its role; and a role dropped, or a
 * token revoked, ends its sessions at their next request.
 */
final class LoginTest {

    @TempDir
    Path dir;

    final SecretEntropy entropy = SecretEntropy.seeded(5);
    ClientHost.Linked admin;
    String at;

    @BeforeEach
    void open() throws Exception {
        admin = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), "tcp:127.0.0.1:0",
                "tcp:127.0.0.1:0");
        at = admin.serverRuntime().await(Listening.TOPIC, 1, Duration.ofSeconds(30)).getLast().address();
    }

    @AfterEach
    void close() {
        admin.engine().close();
    }

    Shard shard() {
        return admin.server().shard();
    }

    void ok(SecurityChange change) {
        assertTrue(shard().secure(change, Role.OWNER).committed(), change.toString());
    }

    /** A new client runtime at the server, logged in with {@code credentials}. */
    ClientEngine connect(Credentials credentials) {
        ClientRuntimeWiring wiring = new ClientRuntimeWiring();
        Runtimes.Running client = Runtimes.of(wiring).launch("--connect.server.address=" + at);
        assertTrue(client.started());
        return ClientEngine.over(wiring, client::stop, credentials);
    }

    String refusal(Credentials credentials) {
        return assertThrows(EngineException.class, () -> connect(credentials).close()).getMessage();
    }

    void reads(ClientEngine e) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertTrue(t != null);
        }
    }

    @Test
    void aWrongPasswordAndAnUnknownRoleAreRefusedAlike() {
        ok(new SecurityChange.CreateRole(Role.user("alice")));
        ok(new SecurityChange.SetPassword("alice",
                Passwords.verifier("right".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
        String wrong = refusal(Credentials.password("alice", "wrong".toCharArray()));
        String unknown = refusal(Credentials.password("nobody", "wrong".toCharArray()));
        assertEquals(wrong, unknown);
        assertTrue(wrong.contains("authentication failed"), wrong);
        try (ClientEngine e = connect(Credentials.password("alice", "right".toCharArray()))) {
            reads(e);
        }
    }

    /**
     * G4: the server closes the link of a login it refuses, once the refusal is written, and no other's. The client's
     * connect end makes the link again, and nothing logs in on it, so a wrong password is one attempt.
     */
    @Test
    void aRefusedLoginsLinkIsClosedAndTheClientDoesNotLogInAgain() throws Exception {
        ok(new SecurityChange.CreateRole(Role.user("fay")));
        ok(new SecurityChange.SetPassword("fay",
                Passwords.verifier("right".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
        Runtimes.Running server = admin.serverRuntime();
        int before = states(server, LinkState.CONNECTED).size();
        ClientRuntimeWiring wiring = new ClientRuntimeWiring();
        Runtimes.Running client = Runtimes.of(wiring).launch("--connect.server.address=" + at);
        try {
            assertTrue(client.started());
            EngineException e = assertThrows(EngineException.class, () -> ClientEngine.over(wiring, () -> {
                // left running, to see what its connect end does next
            }, Credentials.password("fay", "wrong".toCharArray())));
            assertTrue(e.getMessage().contains("authentication failed"), "told before the link closed: " + e);
            LinkState closed = server.await(LinkState.TOPIC, s -> s.state().equals(LinkState.CLOSED),
                    Duration.ofSeconds(30));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (states(server, LinkState.CONNECTED).size() < before + 2 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            List<String> connected = states(server, LinkState.CONNECTED);
            assertEquals(before + 2, connected.size(), "the connect end is back, as a new peer: " + connected);
            assertEquals(closed.runtime(), connected.get(before));
            Thread.sleep(1_000);        // a second login would be refused, and its link closed, within 100 ms (A-19)
            assertEquals(List.of(closed.runtime()), states(server, LinkState.CLOSED));
            assertEquals(1, admin.engine().security().audit(Timestamp.ZERO, Timestamp.MAX).stream()
                    .filter(a -> a.role().equals("fay") && a.event().equals("login refused")).count());
            reads(admin.engine());      // its link is another's, and stays
        } finally {
            client.stop();
        }
    }

    /** The links the server has said are in {@code state}, in order. */
    private static List<String> states(Runtimes.Running server, String state) {
        return server.heard(LinkState.TOPIC).stream().filter(s -> s.state().equals(state)).map(LinkState::runtime)
                .toList();
    }

    @Test
    void theOwnerIsLetInOnlyOverAnInVmLink() {
        assertTrue(refusal(null).contains("authentication failed"));
    }

    @Test
    void aTokenLogsInAsItsRoleAndEndsWhenRevoked() {
        ok(new SecurityChange.CreateRole(Role.user("svc")));
        long now = shard().nowMicros();
        long life = 3_600_000_000L;
        Tokens.Made t = Tokens.create("svc", now, now + life, entropy);
        ok(new SecurityChange.CreateToken(t.info().id(), "svc", life, t.verifier()));
        try (ClientEngine e = connect(Credentials.token(t.text()))) {
            reads(e);
            ok(new SecurityChange.RevokeToken(t.info().id()));
            assertThrows(EngineException.class, () -> reads(e), "a revoked token's session ends");
        }
        assertTrue(refusal(Credentials.token(t.text())).contains("authentication failed"));
    }

    @Test
    void rolesPasswordsAndTokensAreChangedOverTheWireAndNoSecretCrosses() {
        Security admin = this.admin.engine().security();
        assertTrue(admin.change(new SecurityChange.CreateRole(Role.user("carol"))).committed());
        assertTrue(admin.setPassword("carol", "first".toCharArray()).committed());
        assertEquals(Optional.of(Role.user("carol")), admin.role("carol"));
        assertTrue(admin.roles().stream().anyMatch(r -> r.name().equals("carol")));
        String token = admin.createToken("carol", 3_600_000_000L);
        assertEquals(1, admin.tokens("carol").size());
        try (ClientEngine carol = connect(Credentials.password("carol", "first".toCharArray()))) {
            Security own = carol.security();
            assertTrue(own.setPassword("carol", "second".toCharArray()).committed(), "a role sets its own (A-23)");
            assertEquals(1, own.tokens("carol").size());
            assertThrows(EngineException.class, () -> own.setPassword(ClientHost.ADMIN, "mine".toCharArray()),
                    "but not another's");
            assertThrows(EngineException.class, () -> own.tokens(ClientHost.ADMIN));
            assertThrows(EngineException.class, () -> own.change(new SecurityChange.CreateRole(Role.user("dave"))));
        }
        assertTrue(refusal(Credentials.password("carol", "first".toCharArray())).contains("authentication failed"));
        try (ClientEngine carol = connect(Credentials.password("carol", "second".toCharArray()));
             ClientEngine byToken = connect(Credentials.token(token))) {
            reads(carol);
            reads(byToken);
        }
    }

    /** A-14: a login and a refused one each leave a record, which the admin reads over the wire. */
    @Test
    void loginsAndRefusedLoginsAreAudited() {
        dev.vexelray.knowledge.api.Timestamp from = dev.vexelray.knowledge.api.Timestamp.ZERO;
        ok(new SecurityChange.CreateRole(Role.user("dan")));
        ok(new SecurityChange.SetPassword("dan",
                Passwords.verifier("pw".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
        try (ClientEngine dan = connect(Credentials.password("dan", "pw".toCharArray()))) {
            reads(dan);
        }
        refusal(Credentials.password("dan", "wrong".toCharArray()));
        java.util.List<dev.vexelray.knowledge.api.security.SecurityEvent> dans = admin.engine().security()
                .audit(from, dev.vexelray.knowledge.api.Timestamp.MAX).stream()
                .filter(e -> e.role().equals("dan")).toList();
        assertEquals(java.util.List.of("login", "login refused"),
                dans.stream().map(dev.vexelray.knowledge.api.security.SecurityEvent::event).toList(), dans.toString());
        assertEquals("SCRAM-SHA-256", dans.get(0).detail(), "the mechanism");
    }

    /** A-18: a role's sessions.max, the tightest of the roles it is, refuses one more login past it. */
    @Test
    void aRolesSessionsMaxRefusesOneMoreLogin() {
        ok(new SecurityChange.CreateRole(Role.group("pair").limits(0, 2)));
        ok(new SecurityChange.CreateRole(Role.user("eve")));
        ok(new SecurityChange.AddMember("eve", "pair"));
        ok(new SecurityChange.SetPassword("eve",
                Passwords.verifier("pw".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
        try (ClientEngine one = connect(Credentials.password("eve", "pw".toCharArray()));
             ClientEngine two = connect(Credentials.password("eve", "pw".toCharArray()))) {
            reads(one);
            reads(two);
            String third = refusal(Credentials.password("eve", "pw".toCharArray()));
            assertTrue(third.contains("sessions.max"), third);
        }
    }

    @Test
    void aDroppedRolesSessionEndsAtItsNextRequest() {
        ok(new SecurityChange.CreateRole(Role.user("bob")));
        ok(new SecurityChange.SetPassword("bob",
                Passwords.verifier("pw".toCharArray(), entropy, Passwords.MIN_ITERATIONS)));
        try (ClientEngine e = connect(Credentials.password("bob", "pw".toCharArray()))) {
            reads(e);
            ok(new SecurityChange.DropRole("bob"));
            assertThrows(EngineException.class, () -> reads(e), "a dropped role's session ends");
        }
    }
}
