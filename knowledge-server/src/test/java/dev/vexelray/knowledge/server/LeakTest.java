package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.auth.Scram;
import dev.vexelray.knowledge.auth.Tokens;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientRuntimeWiring;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan §1 item 6: no secret leaks. A server over loopback TCP, reached through a relay that records every byte each
 * connection carries each way, with its standard output and error, the JDK's log and the security audit captured,
 * and the text of every exception a client is given. Logins by password and by token, right and wrong, by known and
 * unknown roles, a revoked token, reads and security reads all go over it. Then each secret is searched for, as its
 * bytes and in hex and base64: a password, a salted password, a token's secret, and a stored verifier's keys.
 *
 * <p>Verifiers made in process must appear nowhere. A password set and a token made over the wire send their verifier
 * by design ({@link Security#setPassword}, A-23), so for those only the password, the salted password and the secret
 * must not appear.
 */
final class LeakTest {

    @TempDir
    Path dir;

    final SecretEntropy entropy = SecretEntropy.seeded(23);

    static final TableDef NOTE = TableDef.builder("note").column("text", ColumnType.TEXT).notNull().build();

    /** Each secret by name, as bytes. */
    final Map<String, byte[]> secrets = new LinkedHashMap<>();
    final List<String> exceptions = new ArrayList<>();
    String at;

    @Test
    void noSecretCrossesALinkOrReachesALogOrAnExceptionsText() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream wasOut = System.out;
        PrintStream wasErr = System.err;
        PrintStream tee = new PrintStream(new Tee(out, wasOut), true, StandardCharsets.UTF_8);
        StringBuilder jul = new StringBuilder();
        Handler handler = new Handler() {
            @Override
            public synchronized void publish(LogRecord r) {
                jul.append(r.getLevel()).append(' ').append(r.getMessage()).append(' ')
                        .append(java.util.Arrays.toString(r.getParameters())).append('\n');
                if (r.getThrown() != null) {
                    jul.append(trace(r.getThrown()));
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger root = Logger.getLogger("");
        root.addHandler(handler);
        System.setOut(tee);
        System.setErr(tee);
        List<byte[]> wire;
        List<SecurityEvent> audit;
        try {
            int port = ClientHost.freePort();
            try (Relay relay = new Relay(port, true)) {
                at = relay.address();
                ClientHost.Linked admin = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                        "tcp:127.0.0.1:" + port, at);
                try {
                    audit = exercise(admin);
                } finally {
                    admin.engine().close();
                }
                wire = relay.recorded();
            }
        } finally {
            System.setOut(wasOut);
            System.setErr(wasErr);
            root.removeHandler(handler);
        }
        assertTrue(wire.size() >= 2 * 8, "every connection was recorded: " + wire.size() + " streams");
        String logs = out.toString(StandardCharsets.UTF_8) + jul;
        StringBuilder auditText = new StringBuilder();
        audit.forEach(e -> auditText.append(e).append('\n'));
        assertTrue(auditText.toString().contains("login refused"), "the audit was read: " + auditText);
        List<String> found = new ArrayList<>();
        for (Map.Entry<String, byte[]> s : secrets.entrySet()) {
            for (Map.Entry<String, byte[]> form : forms(s.getValue()).entrySet()) {
                String where = s.getKey() + " (" + form.getKey() + ")";
                for (int i = 0; i < wire.size(); i++) {
                    if (indexOf(wire.get(i), form.getValue()) >= 0) {
                        found.add(where + " on the wire, stream " + i);
                    }
                }
                String text = new String(form.getValue(), StandardCharsets.ISO_8859_1);
                if (logs.contains(text)) {
                    found.add(where + " in the log");
                }
                if (auditText.indexOf(text) >= 0) {
                    found.add(where + " in the audit");
                }
                for (String e : exceptions) {
                    if (e.contains(text)) {
                        found.add(where + " in an exception's text: " + e.lines().findFirst().orElse(""));
                    }
                }
            }
        }
        assertEquals(List.of(), found, "secrets leaked");
        System.out.println("[leak scan] " + secrets.size() + " secrets, each as bytes, hex and base64, in "
                + wire.size() + " streams of " + wire.stream().mapToInt(b -> b.length).sum() + " bytes, "
                + logs.length() + " characters of log, " + audit.size() + " audit records and " + exceptions.size()
                + " exceptions: none found");
    }

    /** The scan itself finds a secret: a token's, inside its text, and each form of one inside other bytes. */
    @Test
    void theScanFindsASecretPlantedInAnyForm() {
        for (int i = 0; i < 6; i++) {
            Tokens.Made t = Tokens.create("leaky", 0, 0, entropy);
            byte[] secret = Tokens.parse(t.text()).secret().bytes().clone();
            byte[] text = ("noise " + t.text() + " noise").getBytes(StandardCharsets.ISO_8859_1);
            assertTrue(forms(secret).values().stream().anyMatch(f -> indexOf(text, f) >= 0), t.text());
            for (Map.Entry<String, byte[]> f : forms(secret).entrySet()) {
                byte[] noise = entropy.bytes(5 + i);
                byte[] planted = new byte[noise.length * 2 + f.getValue().length];
                System.arraycopy(noise, 0, planted, 0, noise.length);
                System.arraycopy(f.getValue(), 0, planted, noise.length, f.getValue().length);
                System.arraycopy(noise, 0, planted, noise.length + f.getValue().length, noise.length);
                assertTrue(indexOf(planted, f.getValue()) >= 0, f.getKey());
            }
            for (int pad = 0; pad < 3; pad++) {
                byte[] prefixed = new byte[pad + secret.length + 2];
                System.arraycopy(secret, 0, prefixed, pad, secret.length);
                byte[] encoded = Base64.getEncoder().encode(prefixed);
                assertTrue(forms(secret).values().stream().anyMatch(f -> indexOf(encoded, f) >= 0),
                        "base64 at alignment " + pad);
            }
        }
    }

    /** Everything a session does that touches a secret,through the relay; answers the audit, read at the end. */
    private List<SecurityEvent> exercise(ClientHost.Linked admin) {
        Shard shard = admin.server().shard();
        Security security = admin.engine().security();
        keep("the admin's password", ClientHost.PASSWORD.getBytes(StandardCharsets.UTF_8));
        keepVerifier("the admin", ClientHost.PASSWORD, shard.password(ClientHost.ADMIN).orElseThrow(), true);

        // In process: a role, its password and a token, whose verifiers never cross.
        ok(shard, new SecurityChange.CreateRole(Role.user("leaky")));
        String password = "leaky's own password";
        ScramVerifier v = Passwords.verifier(password.toCharArray(), entropy, Passwords.MIN_ITERATIONS);
        ok(shard, new SecurityChange.SetPassword("leaky", v));
        keep("leaky's password", password.getBytes(StandardCharsets.UTF_8));
        keepVerifier("leaky", password, v, true);
        long now = shard.nowMicros();
        Tokens.Made token = Tokens.create("leaky", now, now + 3_600_000_000L, entropy);
        ok(shard, new SecurityChange.CreateToken(token.info().id(), "leaky", 3_600_000_000L, token.verifier()));
        keepToken("leaky's token", token.text(), token.verifier(), true);

        assertTrue(admin.engine().ddl(Ddl.createTable(NOTE)).committed());
        ok(shard, new SecurityChange.AddGrant(Grant.on("leaky", Action.SELECT, "note")));
        ok(shard, new SecurityChange.AddGrant(Grant.on("leaky", Action.INSERT, "note")));

        // Over the wire: logins right and wrong, reads, and the security reads.
        try (ClientEngine e = connect(Credentials.password("leaky", password.toCharArray()))) {
            writesAndReads(e);
            e.security().tokens("leaky");
            e.security().role("leaky");
        }
        try (ClientEngine e = connect(Credentials.token(token.text()))) {
            writesAndReads(e);
        }
        refused(Credentials.password("leaky", "not leaky's password".toCharArray()));
        refused(Credentials.password("nobody", password.toCharArray()));
        String wrongSecret = token.text().substring(0, token.text().length() - 4) + "AAAA";
        refused(Credentials.token(wrongSecret));
        refused(Credentials.token("kvt_0123456789abcdef_" + token.text().substring(token.text().lastIndexOf('_') + 1)));
        security.roles();
        security.tokens("leaky");
        security.grants("leaky");

        // Over the wire: a password set and a token made, whose verifiers cross by design (A-23).
        String second = "leaky's second password";
        assertTrue(security.setPassword("leaky", second.toCharArray()).committed());
        keep("leaky's second password", second.getBytes(StandardCharsets.UTF_8));
        keepVerifier("leaky, set over the wire", second, shard.password("leaky").orElseThrow(), false);
        String made = security.createToken("leaky", 3_600_000_000L);
        keepToken("a token made over the wire", made, null, false);
        try (ClientEngine e = connect(Credentials.password("leaky", second.toCharArray()));
             ClientEngine byToken = connect(Credentials.token(made))) {
            writesAndReads(e);
            writesAndReads(byToken);
        }
        ok(shard, new SecurityChange.RevokeToken(token.info().id()));
        refused(Credentials.token(token.text()));
        try (Txn t = admin.engine().begin(TxnOptions.snapshot())) {
            t.insert("missing", Row.of("x"));
        } catch (RuntimeException e) {
            exceptions.add(trace(e));
        }
        return security.audit(Timestamp.ZERO, null);
    }

    private void writesAndReads(ClientEngine e) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("note", Row.of("a note"));
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        try (Txn t = e.begin(TxnOptions.snapshot()); dev.vexelray.knowledge.api.RowCursor c = t.scan("note")) {
            assertTrue(c.next());
        }
    }

    private static void ok(Shard shard, SecurityChange change) {
        assertTrue(shard.secure(change, Role.OWNER).committed(), change.toString());
    }

    private ClientEngine connect(Credentials credentials) {
        ClientRuntimeWiring wiring = new ClientRuntimeWiring();
        Runtimes.Running client = Runtimes.of(wiring).launch("--connect.server.address=" + at);
        assertTrue(client.started());
        return ClientEngine.over(wiring, client::stop, credentials);
    }

    private void refused(Credentials credentials) {
        EngineException e = assertThrows(EngineException.class, () -> connect(credentials).close());
        exceptions.add(trace(e));
        exceptions.add(String.valueOf(credentials));
    }

    private void keep(String name, byte[] secret) {
        secrets.put(name, secret);
    }

    /** A password's salted password, and if {@code keys}, its verifier's stored and server keys. */
    private void keepVerifier(String whose, String password, ScramVerifier v, boolean keys) {
        keep(whose + "'s salted password", Scram.saltedPassword(password.toCharArray(), v.salt(), v.iterations()));
        if (keys) {
            keep(whose + "'s StoredKey", v.storedKey());
            keep(whose + "'s ServerKey", v.serverKey());
        }
    }

    /** A token's secret, and if {@code keys}, its verifier's keys. */
    private void keepToken(String name, String text, ScramVerifier v, boolean keys) {
        keep(name + "'s secret", Tokens.parse(text).secret().bytes().clone());
        if (keys) {
            keep(name + "'s StoredKey", v.storedKey());
            keep(name + "'s ServerKey", v.serverKey());
        }
    }

    /**
     * The forms a secret is searched for in: its bytes, hex in either case, and base64 and base64url at each of the
     * three alignments it may have inside a longer text (the characters that depend only on it).
     */
    static Map<String, byte[]> forms(byte[] s) {
        Map<String, byte[]> f = new LinkedHashMap<>();
        f.put("bytes", s);
        f.put("hex", HexFormat.of().formatHex(s).getBytes(StandardCharsets.ISO_8859_1));
        f.put("HEX", HexFormat.of().withUpperCase().formatHex(s).getBytes(StandardCharsets.ISO_8859_1));
        for (int pad = 0; pad < 3; pad++) {
            byte[] padded = new byte[pad + s.length];
            System.arraycopy(s, 0, padded, pad, s.length);
            for (Base64.Encoder enc : List.of(Base64.getEncoder(), Base64.getUrlEncoder())) {
                String e = enc.withoutPadding().encodeToString(padded);
                int from = pad == 0 ? 0 : 4;
                int to = e.length() - 4;
                f.put((enc == Base64.getEncoder() ? "base64" : "base64url") + "@" + pad,
                        e.substring(from, to).getBytes(StandardCharsets.ISO_8859_1));
            }
        }
        return f;
    }

    static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    static String trace(Throwable t) {
        StringWriter w = new StringWriter();
        t.printStackTrace(new PrintWriter(w));
        return w.toString();
    }

    /** Writes to both: what is captured, and where it would have gone. */
    private static final class Tee extends java.io.OutputStream {
        private final java.io.OutputStream a;
        private final java.io.OutputStream b;

        Tee(java.io.OutputStream a, java.io.OutputStream b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public synchronized void write(int c) throws java.io.IOException {
            a.write(c);
            b.write(c);
        }

        @Override
        public synchronized void write(byte[] buf, int off, int len) throws java.io.IOException {
            a.write(buf, off, len);
            b.write(buf, off, len);
        }
    }
}
