package dev.vexelray.knowledge.auth;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.time.SecretEntropy;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The exchange of M6 plan A-8 at both ends, as messages (§1 item 5): RFC 7677's exchange replayed message for message;
 * a recorded proof refused under a new server nonce; a wrong password and an unknown role answered alike; a token
 * proved without its secret crossing; and what each end refuses.
 */
final class ScramExchangeTest {

    static final String CLIENT_NONCE = "rOprNGfwEbeRWgbNEkqO";
    static final String SERVER_NONCE = "%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0";
    static final String SERVER_FIRST = "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,"
            + "i=4096";
    static final String CLIENT_FINAL = "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
            + "p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=";
    static final String SERVER_FINAL = "v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=";

    /** Verifiers from maps, with a fixed server secret. */
    static final class Stored implements Verifiers {
        final Map<String, Login> passwords = new HashMap<>();
        final Map<String, Login> tokens = new HashMap<>();

        @Override
        public Optional<Login> password(String role) {
            return Optional.ofNullable(passwords.get(role));
        }

        @Override
        public Optional<Login> token(String id) {
            return Optional.ofNullable(tokens.get(id));
        }

        @Override
        public Secret serverSecret() {
            return new Secret(new byte[32]);
        }
    }

    static ScramVerifier rfcVerifier() {
        byte[] salt = Base64.getDecoder().decode("W22ZaJ0SNY7soEsUEjb6gQ==");
        return Passwords.of(salt, 4096, Scram.saltedPassword("pencil".toCharArray(), salt, 4096));
    }

    @Test
    void rfc7677sExchangeIsReplayedMessageForMessage() {
        Stored stored = new Stored();
        stored.passwords.put("user", new Verifiers.Login("user", rfcVerifier(), null));
        char[] password = "pencil".toCharArray();
        ScramClient client = ScramClient.of(Credentials.password("user", password));
        ScramClient.Exchange c = client.start(CLIENT_NONCE);
        assertEquals("n,,n=user,r=" + CLIENT_NONCE, c.first());
        ScramServer s = ScramServer.start(ScramServer.SCRAM, c.first(), stored, 4096, SERVER_NONCE);
        assertEquals(SERVER_FIRST, s.serverFirst());
        assertEquals(CLIENT_FINAL, c.respond(s.serverFirst()));
        assertArrayEquals(new char[password.length], password, "the password is wiped once salted");
        ScramServer.Success ok = s.finish(CLIENT_FINAL).orElseThrow();
        assertEquals("user", ok.role());
        assertEquals(SERVER_FINAL, ok.serverFinal());
        c.verify(ok.serverFinal());
        assertTrue(s.finish(CLIENT_FINAL).isEmpty(), "an exchange is finished once");

        // A reconnect proves the salted password: the password is gone, and is not needed.
        ScramClient.Exchange again = client.start(SecretEntropy.seeded(1));
        ScramServer s2 = ScramServer.start(ScramServer.SCRAM, again.first(), stored, Crypto.secretEntropy(), 4096);
        String fin = again.respond(s2.serverFirst());
        again.verify(s2.finish(fin).orElseThrow().serverFinal());
    }

    @Test
    void aRecordedProofIsRefusedUnderANewServerNonce() {
        Stored stored = new Stored();
        stored.passwords.put("user", new Verifiers.Login("user", rfcVerifier(), null));
        ScramServer replayed = ScramServer.start(ScramServer.SCRAM, "n,,n=user,r=" + CLIENT_NONCE, stored, 4096,
                "anotherServerNonce0123");
        assertTrue(replayed.finish(CLIENT_FINAL).isEmpty(), "the nonce differs");
        ScramServer forged = ScramServer.start(ScramServer.SCRAM, "n,,n=user,r=" + CLIENT_NONCE, stored, 4096,
                "anotherServerNonce0123");
        String withNewNonce = CLIENT_FINAL.replace(SERVER_NONCE, "anotherServerNonce0123");
        assertTrue(forged.finish(withNewNonce).isEmpty(), "the proof is of the old exchange's message");
    }

    @Test
    void aWrongPasswordAndAnUnknownRoleAreAnsweredAlike() {
        Stored stored = new Stored();
        stored.passwords.put("user", new Verifiers.Login("user", rfcVerifier(), null));
        SecretEntropy e = SecretEntropy.seeded(2);
        List<String> shapes = new java.util.ArrayList<>();
        for (String role : List.of("user", "nobody")) {
            ScramClient.Exchange c = ScramClient.of(Credentials.password(role, "wrong".toCharArray())).start(e);
            ScramServer s = ScramServer.start(ScramServer.SCRAM, c.first(), stored, e, 4096);
            String first = s.serverFirst();
            shapes.add(first.replaceAll("r=[^,]*,s=[^,]*,", "r=,s=,"));
            assertEquals(16, Base64.getDecoder().decode(first.split(",")[1].substring(2)).length,
                    role + "'s salt is 16 bytes");
            assertTrue(s.finish(c.respond(first)).isEmpty(), role);
        }
        assertEquals(shapes.get(0), shapes.get(1), "the same count, and a salt of the same length");
        String a = ScramServer.start(ScramServer.SCRAM, "n,,n=nobody,r=" + CLIENT_NONCE, stored, e, 4096)
                .serverFirst().split(",")[1];
        String b = ScramServer.start(ScramServer.SCRAM, "n,,n=nobody,r=" + CLIENT_NONCE, stored, e, 4096)
                .serverFirst().split(",")[1];
        assertEquals(a, b, "an unknown name always gets the same salt, as a known one does");
        String c = ScramServer.start(ScramServer.SCRAM, "n,,n=noone,r=" + CLIENT_NONCE, stored, e, 4096)
                .serverFirst().split(",")[1];
        assertNotEquals(a, c, "and another name another");
    }

    @Test
    void aTokenIsProvedWithoutItsSecretCrossing() {
        SecretEntropy e = SecretEntropy.seeded(3);
        Tokens.Made made = Tokens.create("ada", 10, 0, e);
        Stored stored = new Stored();
        stored.tokens.put(made.info().id(), new Verifiers.Login("ada", made.verifier(), made.info().id()));
        byte[] secret = Tokens.parse(made.text()).secret().bytes();
        List<String> forms = List.of(made.text().substring(21), Base64.getEncoder().encodeToString(secret),
                java.util.HexFormat.of().formatHex(secret));

        ScramClient client = ScramClient.of(Credentials.token(made.text()));
        assertEquals(made.info().id(), client.user());
        ScramClient.Exchange c = client.start(e);
        ScramServer s = ScramServer.start(ScramServer.TOKEN, c.first(), stored, e, 4096);
        String fin = c.respond(s.serverFirst());
        ScramServer.Success ok = s.finish(fin).orElseThrow();
        assertEquals("ada", ok.role());
        assertEquals(made.info().id(), ok.token());
        c.verify(ok.serverFinal());
        for (String message : List.of(c.first(), s.serverFirst(), fin, ok.serverFinal())) {
            for (String form : forms) {
                assertFalse(message.contains(form), "the secret crosses in " + message);
            }
        }

        // A token by another id, unknown, is answered with a token's exchange, and refused.
        Tokens.Made other = Tokens.create("ada", 10, 0, e);
        ScramClient.Exchange u = ScramClient.of(Credentials.token(other.text())).start(e);
        ScramServer su = ScramServer.start(ScramServer.TOKEN, u.first(), stored, e, 4096);
        assertTrue(su.serverFirst().endsWith(",s=,i=0"));
        assertTrue(su.finish(u.respond(su.serverFirst())).isEmpty());
        assertThrows(EngineException.class, () -> ScramClient.of(Credentials.token("kvt_nope")));
    }

    @Test
    void eachEndRefusesWhatItShould() {
        Stored stored = new Stored();
        stored.passwords.put("user", new Verifiers.Login("user", rfcVerifier(), null));
        SecretEntropy e = SecretEntropy.seeded(4);
        ScramClient.Exchange c = ScramClient.of(Credentials.password("user", "pencil".toCharArray())).start(e);
        EngineException few = assertThrows(EngineException.class,
                () -> c.respond("r=" + c.first().substring(c.first().indexOf("r=") + 2) + "xyz,s=AAAA,i=1"));
        assertTrue(few.getMessage().contains("fewer than 4096"), few.getMessage());
        ScramClient.Exchange d = ScramClient.of(Credentials.password("user", "pencil".toCharArray())).start(e);
        ScramServer s = ScramServer.start(ScramServer.SCRAM, d.first(), stored, e, 4096);
        d.respond(s.serverFirst());
        assertThrows(EngineException.class, () -> d.verify("v=" + Base64.getEncoder().encodeToString(new byte[32])),
                "a server without the verifier");
        assertThrows(IllegalArgumentException.class,
                () -> ScramServer.start("PLAIN", d.first(), stored, e, 4096));
        assertThrows(IllegalArgumentException.class,
                () -> ScramServer.start(ScramServer.SCRAM, "y,,n=user,r=" + CLIENT_NONCE, stored, e, 4096));
        assertThrows(IllegalArgumentException.class,
                () -> ScramServer.start(ScramServer.SCRAM, "n,,n=user,r=short", stored, e, 4096));
        ScramServer t = ScramServer.start(ScramServer.SCRAM, d.first(), stored, e, 4096);
        assertTrue(t.finish("c=biws,r=x,p=!!").isEmpty(), "malformed");

        ScramVerifier v = rfcVerifier();
        assertFalse(v.toString().contains(Base64.getEncoder().encodeToString(v.storedKey())));
        assertEquals("[secret]", new Secret(new byte[] {1, 2}).toString());
        assertEquals("password of user", Credentials.password("user", "pencil".toCharArray()).toString());
        Tokens.Made made = Tokens.create("ada", 0, 0, e);
        assertEquals("token " + made.info().id(), Credentials.token(made.text()).toString());
        assertFalse(made.toString().contains(made.text()));
    }
}
