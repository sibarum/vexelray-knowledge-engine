package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.Tokens;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Listening;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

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
