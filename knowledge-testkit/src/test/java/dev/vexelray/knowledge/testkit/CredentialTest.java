package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.ScramClient;
import dev.vexelray.knowledge.auth.ScramServer;
import dev.vexelray.knowledge.auth.Verifiers;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.shard.ShardVerifiers;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W4: credentials in {@code $credential} (A-9), set and read in process. A password's or token's verifier is
 * stored, survives a restart, and logs in through {@link ShardVerifiers} by a whole exchange; a role locked, unable to
 * log in, dropped, or a token revoked or expired, no longer does, and is answered as an unknown name. Who may change
 * whose credentials is checked.
 */
final class CredentialTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    final List<LocalDriver> drivers = new ArrayList<>();
    final SecretEntropy entropy = SecretEntropy.seeded(11);

    ShardEngine open() throws IOException {
        LocalDriver d = new LocalDriver();
        drivers.add(d);
        Engine e = Hosts.open(io, EngineTest.SETTINGS, d);
        open.add(e);
        return Hosts.inProcess(e);
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        for (LocalDriver d : drivers) {
            if (d.failure() != null) {
                throw new AssertionError("a step failed", d.failure());
            }
        }
    }

    static void ok(Security s, SecurityChange change) {
        assertTrue(s.change(change).committed(), change.toString());
    }

    ScramVerifier verifier(String password) {
        return Passwords.verifier(password.toCharArray(), entropy, Passwords.MIN_ITERATIONS);
    }

    /** A whole exchange against {@code v}: the role it logs in as, or empty. */
    Optional<String> login(Verifiers v, Credentials c) {
        ScramClient client = ScramClient.of(c);
        ScramClient.Exchange x = client.start(entropy);
        ScramServer s = ScramServer.start(client.mechanism(), x.first(), v, entropy, Passwords.MIN_ITERATIONS);
        String fin;
        try {
            fin = x.respond(s.serverFirst());
        } catch (EngineException e) {
            return Optional.empty();
        }
        Optional<ScramServer.Success> ok = s.finish(fin);
        ok.ifPresent(o -> x.verify(o.serverFinal()));
        return ok.map(ScramServer.Success::role);
    }

    Credentials password(String role, String password) {
        return Credentials.password(role, password.toCharArray());
    }

    @Test
    void aPasswordAndATokenLogInAndSurviveARestart() throws IOException {
        ShardEngine e = open();
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.SetPassword("ada", verifier("pencil")));
        String token = s.createToken("ada", 0);
        ShardVerifiers v = new ShardVerifiers(e.shard(), entropy);
        assertEquals(Optional.of("ada"), login(v, password("ada", "pencil")));
        assertEquals(Optional.of("ada"), login(v, Credentials.token(token)));
        assertEquals(Optional.empty(), login(v, password("ada", "pen")));
        assertEquals(Optional.empty(), login(v, password("bob", "pencil")));
        byte[] secret = v.serverSecret().bytes();
        List<TokenInfo> tokens = s.tokens("ada");
        assertEquals(1, tokens.size());
        assertEquals(0, tokens.get(0).expiresMicros());
        e.close();

        ShardEngine after = open();
        ShardVerifiers w = new ShardVerifiers(after.shard(), SecretEntropy.seeded(99));
        assertEquals(Optional.of("ada"), login(w, password("ada", "pencil")));
        assertEquals(Optional.of("ada"), login(w, Credentials.token(token)));
        assertArrayEquals(secret, w.serverSecret().bytes(), "the server's secret is made once and kept");
        assertEquals(tokens, after.security().tokens("ada"));
    }

    @Test
    void aLoginEndsWithItsRoleOrToken() throws IOException, InterruptedException {
        ShardEngine e = open();
        Security s = e.security();
        ShardVerifiers v = new ShardVerifiers(e.shard(), entropy);
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.SetPassword("ada", verifier("pencil")));
        String token = s.createToken("ada", 0);
        String id = s.tokens("ada").get(0).id();

        ok(s, new SecurityChange.AlterRole(Role.user("ada").locked(true)));
        assertEquals(Optional.empty(), login(v, password("ada", "pencil")), "locked");
        assertEquals(Optional.empty(), login(v, Credentials.token(token)), "locked");
        assertFalse(v.live("ada", null));
        ok(s, new SecurityChange.AlterRole(Role.group("ada")));
        assertEquals(Optional.empty(), login(v, password("ada", "pencil")), "cannot log in");
        ok(s, new SecurityChange.AlterRole(Role.user("ada")));
        assertEquals(Optional.of("ada"), login(v, password("ada", "pencil")));
        assertTrue(v.live("ada", id));

        ok(s, new SecurityChange.RevokeToken(id));
        assertEquals(Optional.empty(), login(v, Credentials.token(token)), "revoked");
        assertFalse(v.live("ada", id));
        ok(s, new SecurityChange.RevokeToken(id));

        String brief = s.createToken("ada", 1);
        String briefId = s.tokens("ada").get(0).id();
        Thread.sleep(5);
        assertEquals(Optional.empty(), login(v, Credentials.token(brief)), "expired");
        assertFalse(v.live("ada", briefId));

        ok(s, new SecurityChange.ClearPassword("ada"));
        assertEquals(Optional.empty(), login(v, password("ada", "pencil")), "no password");
        ok(s, new SecurityChange.SetPassword("ada", verifier("quill")));
        s.createToken("ada", 0);
        ok(s, new SecurityChange.DropRole("ada"));
        assertFalse(v.live("ada", null));
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        assertEquals(Optional.empty(), login(v, password("ada", "quill")), "a dropped role's credentials go with it");
        assertEquals(List.of(), s.tokens("ada"));
    }

    @Test
    void aRoleChangesItsOwnCredentialsAndAdminAnyones() throws IOException {
        ShardEngine e = open();
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.CreateRole(Role.user("bob")));
        ok(s, new SecurityChange.CreateRole(Role.user("root").with(Privilege.ADMIN)));
        Security ada = e.as("ada").security();
        ok(ada, new SecurityChange.SetPassword("ada", verifier("pencil")));
        String own = ada.createToken("ada", 0);
        assertTrue(own.startsWith("kvt_"));
        assertEquals(1, ada.tokens("ada").size());
        EngineException x = assertThrows(EngineException.class,
                () -> ada.change(new SecurityChange.SetPassword("bob", verifier("x"))));
        assertTrue(x.getMessage().contains("needs ADMIN"), x.getMessage());
        assertThrows(EngineException.class, () -> ada.createToken("bob", 0));
        assertThrows(EngineException.class, () -> ada.tokens("bob"));
        String bobs = e.as("root").security().createToken("bob", 0);
        String bobsId = e.security().tokens("bob").get(0).id();
        assertThrows(EngineException.class, () -> ada.change(new SecurityChange.RevokeToken(bobsId)));
        ok(e.as("bob").security(), new SecurityChange.RevokeToken(bobsId));
        assertThrows(EngineException.class,
                () -> s.change(new SecurityChange.SetPassword(Role.OWNER, verifier("x"))), "$owner logs in by none");
        assertThrows(EngineException.class,
                () -> s.change(new SecurityChange.SetPassword("nobody", verifier("x"))));
        assertFalse(bobs.isEmpty());

        // The engine's own iteration count, once: 600,000.
        assertTrue(e.security().setPassword("bob", "slow but sure".toCharArray()).committed());
        ShardVerifiers v = new ShardVerifiers(e.shard(), entropy);
        assertEquals(Passwords.ITERATIONS, v.password("bob").orElseThrow().verifier().iterations());
    }
}
