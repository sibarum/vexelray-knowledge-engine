package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.acceptance.Workload;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.client.KnowledgeClient;
import dev.vexelray.knowledge.embedded.KnowledgeEmbedded;

import java.nio.file.Path;

/**
 * The client acceptance binary, {@code knowledge-client-workload} (slice 5 plan §1 item 8): the acceptance workload as
 * an application runs it, on an engine from {@link KnowledgeClient} or {@link KnowledgeEmbedded}. It is no runtime of
 * its own; the ones it needs are those two's.
 *
 * <p>Usage: {@code knowledge-client-workload <engine> <part> <phase>}. The engine is a server's address
 * ({@code tcp:<host>:<port>} or {@code uds:<path>}), or {@code embedded:<dir>}. A phase prints
 * {@code ok <part> <phase> <found>} and exits 0, or prints {@code failed: ...} and exits 1. The kill test's writer
 * ({@code kill write}) prints {@code acked <n>} after each commit until killed.
 *
 * <p>Two parts are only here, not among {@link Workload}'s: {@link ClaimPart} ({@code claims}) and {@link EmbedPart}
 * ({@code embed}), what an application does with priority transactions and an embedder (slice 6 plan §1 item 10).
 */
public final class ClientWorkload {

    private static final String EMBEDDED = "embedded:";

    /** The role a server is logged in to as, with {@link #PASSWORD}, from the environment (M6 plan §6.6). */
    static final String ROLE = "KNOWLEDGE_ROLE";

    /** Its password, from the environment, so it is in no command line. */
    static final String PASSWORD = "KNOWLEDGE_PASSWORD";

    /** A token to log in with instead, from the environment. */
    static final String TOKEN = "KNOWLEDGE_TOKEN";

    private ClientWorkload() {
    }

    public static void main(String[] args) {
        if (args.length != 3) {
            System.err.println("usage: knowledge-client-workload <address> | embedded:<dir> <part> <phase>");
            System.exit(2);
        }
        String part = args[1];
        String phase = args[2];
        try {
            String found;
            try (Engine engine = open(args[0])) {
                if (part.equals("kill") && phase.equals("write")) {
                    write(engine);
                }
                found = switch (part) {
                    case "claims" -> ClaimPart.phase(engine, phase);
                    case "embed" -> EmbedPart.phase(engine, phase);
                    case "kill" -> Workload.phase(engine, part, 0);
                    default -> Workload.phase(engine, part, Integer.parseInt(phase));
                };
            }
            // After the close, so a runtime that does not close in order fails the run.
            System.out.println("ok " + part + " " + phase + " " + found);
        } catch (RuntimeException e) {
            System.out.println("failed: " + part + " " + phase + ": " + e);
            System.out.flush();
            System.exit(1);
        }
        // No exit: the runtimes have closed, so nothing keeps the process running.
    }

    private static Engine open(String engine) {
        return engine.startsWith(EMBEDDED)
                ? KnowledgeEmbedded.start(Path.of(engine.substring(EMBEDDED.length())))
                : KnowledgeClient.connect(engine, credentials());
    }

    /** The credentials the environment gives: a token, a role and its password, or none. */
    private static dev.vexelray.knowledge.api.security.Credentials credentials() {
        String token = System.getenv(TOKEN);
        if (token != null) {
            return dev.vexelray.knowledge.api.security.Credentials.token(token);
        }
        String role = System.getenv(ROLE);
        String password = System.getenv(PASSWORD);
        if (role == null || password == null) {
            throw new IllegalArgumentException("a server needs " + ROLE + " and " + PASSWORD + ", or " + TOKEN
                    + ", in the environment");
        }
        return dev.vexelray.knowledge.api.security.Credentials.password(role, password.toCharArray());
    }

    /** Commits the kill test's batches until the process is killed, or a commit fails. */
    private static void write(Engine engine) {
        Workload.Writer writer = new Workload.Writer(engine);
        while (true) {
            System.out.println("acked " + writer.batch());
            System.out.flush();
        }
    }
}
