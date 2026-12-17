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
 */
public final class ClientWorkload {

    private static final String EMBEDDED = "embedded:";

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
                found = Workload.phase(engine, part, part.equals("kill") ? 0 : Integer.parseInt(phase));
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
                : KnowledgeClient.connect(engine);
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
