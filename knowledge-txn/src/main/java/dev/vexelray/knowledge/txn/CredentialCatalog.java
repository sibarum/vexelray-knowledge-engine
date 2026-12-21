package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Credentials as rows of {@code $credential} (M6 plan §6.1, A-3, A-9): each role's password verifier, each token's
 * verifier and facts, and the server's secret. Read only through {@link Shard#password}, {@link Shard#token},
 * {@link Shard#tokens} and {@link Shard#serverSecret}, which {@code knowledge-shard}'s verifiers call: no request
 * answers a row of it (§9 rule 5), and {@code $} objects are never described.
 *
 * <p>Keyed by a kind, then a name: {@code p} and a role's name; {@code t} and a token's id; {@code s} and nothing.
 * Every row begins with its format, 1.
 */
public final class CredentialCatalog {

    private static final int FORMAT = 1;

    /** A token's row: its facts and its verifier. */
    public record Token(TokenInfo info, ScramVerifier verifier) {
    }

    private CredentialCatalog() {
    }

    static byte[] passwordKey(String role) {
        return key("p", role);
    }

    static byte[] tokenKey(String id) {
        return key("t", id);
    }

    static byte[] secretKey() {
        return key("s", "");
    }

    /** The range of every token's row. */
    static byte[][] tokens() {
        return new byte[][] {key("t", ""), key("u", "")};
    }

    private static byte[] key(String kind, String name) {
        return Keys.encode(List.of(ColumnType.TEXT, ColumnType.TEXT), List.of(kind, name));
    }

    // ---- reading ----

    static Optional<ScramVerifier> password(VersionStore store, String role, Timestamp at) throws IOException {
        byte[] row = store.get(SystemObjects.CREDENTIAL, passwordKey(role), at);
        if (row == null) {
            return Optional.empty();
        }
        try {
            ByteReader in = format(row);
            ScramVerifier v = verifier(in);
            end(in);
            return Optional.of(v);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $credential password row: " + e.getMessage());
        }
    }

    static Optional<Token> token(VersionStore store, String id, Timestamp at) throws IOException {
        byte[] row = store.get(SystemObjects.CREDENTIAL, tokenKey(id), at);
        return row == null ? Optional.empty() : Optional.of(decodeToken(row));
    }

    static List<Token> allTokens(VersionStore store, Timestamp at) throws IOException {
        List<Token> out = new ArrayList<>();
        byte[][] range = tokens();
        try (VersionStore.Cursor c = store.scan(SystemObjects.CREDENTIAL, range[0], range[1], at)) {
            while (c.next()) {
                out.add(decodeToken(c.value()));
            }
        }
        out.sort(Comparator.comparing(t -> t.info().id()));
        return out;
    }

    static Optional<byte[]> secret(VersionStore store, Timestamp at) throws IOException {
        byte[] row = store.get(SystemObjects.CREDENTIAL, secretKey(), at);
        if (row == null) {
            return Optional.empty();
        }
        try {
            ByteReader in = format(row);
            byte[] secret = in.readBytes(32);
            end(in);
            return Optional.of(secret);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("the $credential server secret row: " + e.getMessage());
        }
    }

    // ---- rows ----

    /** A password's row, format 1: its verifier. */
    static byte[] encodePassword(ScramVerifier v) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        verifier(out, v);
        return out.toByteArray();
    }

    /** A token's row, format 1: its id, role, when made and when it expires, then its verifier. */
    static byte[] encodeToken(TokenInfo t, ScramVerifier v) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        text(out, t.id());
        text(out, t.role());
        Varint.write(out, t.createdMicros());
        Varint.write(out, t.expiresMicros());
        verifier(out, v);
        return out.toByteArray();
    }

    static Token decodeToken(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = format(row);
            TokenInfo info = new TokenInfo(text(in), text(in), Varint.read(in), Varint.read(in));
            ScramVerifier v = verifier(in);
            end(in);
            return new Token(info, v);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $credential token row: " + e.getMessage());
        }
    }

    /** The server's secret's row, format 1: 32 bytes. */
    static byte[] encodeSecret(byte[] secret) {
        if (secret.length != 32) {
            throw new EngineException("the server's secret is 32 bytes");
        }
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        out.writeBytes(secret);
        return out.toByteArray();
    }

    private static void verifier(ByteWriter out, ScramVerifier v) {
        byte[] salt = v.salt();
        Varint.write(out, salt.length);
        out.writeBytes(salt);
        Varint.write(out, v.iterations());
        out.writeBytes(v.storedKey());
        out.writeBytes(v.serverKey());
    }

    private static ScramVerifier verifier(ByteReader in) {
        byte[] salt = in.readBytes(Varint.readLength(in, 64));
        int iterations = Varint.readLength(in, Integer.MAX_VALUE);
        return new ScramVerifier(salt, iterations, in.readBytes(32), in.readBytes(32));
    }

    private static ByteReader format(byte[] row) throws StoreCorruptedException {
        ByteReader in = new ByteReader(row);
        long format = Varint.read(in);
        if (format != FORMAT) {
            throw new StoreCorruptedException("a $credential row has format " + format);
        }
        return in;
    }

    private static void end(ByteReader in) throws StoreCorruptedException {
        if (in.hasRemaining()) {
            throw new StoreCorruptedException("bytes after a $credential row");
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }
}
