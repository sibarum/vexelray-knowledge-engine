package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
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
 * the {@link PriorityJob}, which runs what a priority transaction waits for, the {@link TakeJob}, which hands out
 * embedding work,
 * the limits each session keeps to, and what logging in needs (M6 plan §6.3): the verifiers, secret entropy, who each
 * session is ({@link Logins}). The entry that lists it declares the end, {@code @Accept(name = "clients")}, listening
 * at the setting {@code accept.clients.address}.
 */
@Configuration(daemons = {Sessions.class, Feeds.class, ClientPort.class}, jobs = {QueryJob.class, PriorityJob.class, TakeJob.class})
public final class SessionsStarter {

    public SessionsStarter() {
    }

    /** What a session may hold at once (C-12), and for how long without a link (slice 7 plan N-10). */
    @Provides
    public SessionLimits limits(@Setting(value = "knowledge.stream.inflight", def = "1000") int streamInflight,
                                @Setting(value = "knowledge.session.resume", def = "30s") String resume) {
        return new SessionLimits(streamInflight, Durations.parse(resume));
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
                     @Setting(value = "knowledge.auth.init.file", def = "") String init,
                     @Setting(value = "knowledge.auth.init.consume", def = "false") boolean consume,
                     @Setting(value = "accept.clients.address", def = "") String accept,
                     @Setting(value = "knowledge.listen.plaintext", def = "false") boolean plaintext) {
        return new Auth(iterations, init, consume, accept, plaintext);
    }

    /** Who each session logged in as, for {@link Sessions} to write and {@link Feeds} to read (G3). */
    @Provides
    public Logins logins() {
        return new Logins();
    }

    /** The verifiers a login is checked against, over the shard's {@code $credential}. */
    @Provides
    public ShardVerifiers verifiers(Shard shard, SecretEntropy entropy) {
        return new ShardVerifiers(shard, entropy);
    }

    /**
     * Refuses to start, saying why, a server that would accept clients that must log in with no role able to (A-11),
     * or listen in clear beyond this machine without {@code knowledge.listen.plaintext=true} (G1). Called from
     * {@link ClientPort}'s start hook, once the shard's daemons run, so a refusal stops them in order.
     */
    static void mayListen(Shard shard, Auth auth) {
        String accept = auth.accept();
        boolean plaintext = auth.plaintext();
        if (!plaintext && !loopbackOrLocal(accept)) {
            throw new IllegalStateException("this server would accept clients at " + accept + ", in clear: TCP links"
                    + " are not encrypted yet, so rows would cross the network readable, though no password or token"
                    + " does. Listen on UDS or loopback TCP, or set knowledge.listen.plaintext=true to accept that"
                    + " (M6, G1)");
        }
        // One of several replicas does not lead yet, so it cannot read who may log in: it looks once it does.
        String nobody = shard.leads() ? nobodyMayLogIn(shard, auth) : null;
        if (nobody != null) {
            throw new IllegalStateException(nobody);
        }
    }

    /** What is wrong if clients would have to log in, and no admin can (A-11); else {@code null}. */
    static String nobodyMayLogIn(Shard shard, Auth auth) {
        String accept = auth.accept();
        return accept.isEmpty() || accept.startsWith("local:") || !auth.initFile().isEmpty() || hasAdmin(shard) ? null
                : "no role that may log in holds ADMIN, and this server accepts clients at " + accept
                + ", where every client must log in: make one with --init-admin=<name>, which reads its password from"
                + " stdin, or with knowledge.auth.init.file (M6, A-11)";
    }

    /** Whether there is a role that would be an admin, as any replica may tell: a password is only read by the leader. */
    static boolean knowsAdmin(Shard shard) {
        return shard.knownSecurity().roles().values().stream()
                .anyMatch(r -> r.login() && !r.locked() && r.privileges().contains(Privilege.ADMIN));
    }

    /**
     * Whether {@code address} keeps its links on this machine: in-VM, UDS, or TCP on a loopback host. A host that is
     * not an address literal is resolved, and one that does not resolve is not loopback.
     */
    static boolean loopbackOrLocal(String address) {
        if (!address.startsWith("tcp:")) {
            return true;
        }
        String hostPort = address.substring("tcp:".length());
        int colon = hostPort.lastIndexOf(':');
        String host = colon < 0 ? hostPort : hostPort.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        try {
            return java.net.InetAddress.getByName(host).isLoopbackAddress();
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    /** Whether a role that may log in, unlocked and with a password, holds {@code ADMIN} itself. */
    static boolean hasAdmin(Shard shard) {
        return shard.security().roles().values().stream()
                .anyMatch(r -> r.login() && !r.locked() && r.privileges().contains(Privilege.ADMIN)
                        && shard.password(r.name()).isPresent());
    }

    /**
     * Makes the first admin from {@code file}, its first line the role's name, its second the password, if the store
     * has no role that may log in with {@code ADMIN} (A-11). The file is read only then, and nothing of it is logged.
     * Called once the shard's daemons run, since it commits. Another security change at the same moment makes one
     * of the two a conflict, and this one is then tried again.
     */
    static void initAdmin(Shard shard, Path file, SecretEntropy entropy, int iterations, boolean consume) {
        if (hasAdmin(shard)) {
            consume(file, consume);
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
            dev.vexelray.knowledge.api.security.ScramVerifier v;
            try {
                v = Passwords.verifier(password, entropy, iterations);
            } finally {
                Arrays.fill(password, '\0');
            }
            Outcome last = null;
            for (int i = 0; i < ADMIN_TRIES && (last == null || !last.committed()); i++) {
                Role existing = shard.security().roles().get(name);
                last = shard.secure(existing == null ? new SecurityChange.CreateRole(Role.user(name).with(Privilege.ADMIN))
                        : new SecurityChange.AlterRole(new Role(name, true, false,
                        existing.with(Privilege.ADMIN).privileges(), existing.streamInflight(), existing.sessionsMax())),
                        Role.OWNER);
                if (last.committed()) {
                    last = shard.secure(new SecurityChange.SetPassword(name, v), Role.OWNER);
                }
            }
            if (!last.committed()) {
                throw new EngineException("the first admin was not made: " + last);
            }
        } finally {
            Arrays.fill(text, '\0');
        }
        consume(file, consume);
    }

    /** How often making the first admin is tried, each time another change came first. */
    private static final int ADMIN_TRIES = 100;

    static void consume(Path file, boolean consume) {
        if (consume) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                throw new UncheckedIOException("could not delete knowledge.auth.init.file once read", e);
            }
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
