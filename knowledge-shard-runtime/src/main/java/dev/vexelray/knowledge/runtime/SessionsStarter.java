package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.auth.Crypto;
import dev.vexelray.knowledge.auth.Passwords;
import dev.vexelray.knowledge.shard.ShardVerifiers;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.runtime.api.Configuration;
import dev.vexelray.runtime.api.Default;
import dev.vexelray.runtime.api.Provides;
import dev.vexelray.runtime.api.Setting;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * The server's sessions, for a runtime to list as a starter beside {@link ShardStarter} (slice 5 plan §6.2, C-2): the
 * {@link Sessions} daemon, which answers the clients that come by the runtime's accept end, the {@link Feeds} daemon,
 * which sends them their changefeeds, the {@link QueryJob}, which runs their queries off the {@code Sessions} thread,
 * the limits each session keeps to, and what logging in needs (M6 plan §6.3): the verifiers, secret entropy, who each
 * session is ({@link Logins}). The entry that lists it declares the end, {@code @Accept(name = "clients")}, listening
 * at the setting {@code accept.clients.address}.
 */
@Configuration(daemons = {Sessions.class, Feeds.class}, jobs = QueryJob.class)
public final class SessionsStarter {

    public SessionsStarter() {
    }

    /** What a session may hold at once (C-12). */
    @Provides
    public SessionLimits limits(@Setting(value = "knowledge.stream.inflight", def = "1000") int streamInflight) {
        return new SessionLimits(streamInflight);
    }

    /** Randomness for nonces and the server's secret: the operating system's. A default, so a test may seed it. */
    @Provides
    @Default
    public SecretEntropy secretEntropy() {
        return Crypto.secretEntropy();
    }

    /** How many iterations a verifier made here takes. */
    @Provides
    public Auth auth(@Setting(value = "knowledge.auth.iterations", def = "600000") int iterations,
                     @Setting(value = "knowledge.auth.init.file", def = "") String init) {
        return new Auth(iterations, init);
    }

    /** Who each session logged in as, for {@link Sessions} to write and {@link Feeds} to read (G3). */
    @Provides
    public Logins logins() {
        return new Logins();
    }

    /**
     * The verifiers a login is checked against, over the shard's {@code $credential}.
     */
    @Provides
    public ShardVerifiers verifiers(Shard shard, SecretEntropy entropy) {
        return new ShardVerifiers(shard, entropy);
    }

    /** Whether a role that may log in, unlocked, holds {@code ADMIN} itself. */
    static boolean hasAdmin(Shard shard) {
        return shard.security().roles().values().stream()
                .anyMatch(r -> r.login() && !r.locked() && r.privileges().contains(Privilege.ADMIN));
    }

    /**
     * Makes the first admin from {@code file}, its first line the role's name, its second the password, if the store
     * has no role that may log in with {@code ADMIN} (A-11). The file is read only then, and nothing of it is logged.
     * Called once the shard's daemons run, since it commits.
     */
    static void initAdmin(Shard shard, Path file, SecretEntropy entropy, int iterations) {
        if (hasAdmin(shard)) {
            return;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException("could not read knowledge.auth.init.file", e);
        }
        char[] text = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes)).array();
        Arrays.fill(bytes, (byte) 0);
        try {
            int end = indexOf(text, 0);
            int pwEnd = indexOf(text, end + 1);
            if (end <= 0 || pwEnd <= end + 1) {
                throw new EngineException("knowledge.auth.init.file holds two lines: a role's name, then its password");
            }
            String name = new String(text, 0, end).strip();
            char[] password = Arrays.copyOfRange(text, end + 1, pwEnd);
            if (!shard.secure(new SecurityChange.CreateRole(Role.user(name).with(Privilege.ADMIN)), Role.OWNER)
                    .committed()) {
                throw new EngineException("the first admin was not made: a concurrent change");
            }
            shard.secure(new SecurityChange.SetPassword(name, Passwords.verifier(password, entropy, iterations)),
                    Role.OWNER);
        } finally {
            Arrays.fill(text, '\0');
        }
    }

    /** The end of the line starting at {@code from}: its newline, or the text's end. */
    private static int indexOf(char[] text, int from) {
        int i = from;
        while (i < text.length && text[i] != '\n' && text[i] != '\r' && text[i] != '\0') {
            i++;
        }
        return i;
    }
}
