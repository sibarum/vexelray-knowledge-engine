package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Waits for an embedding version's coverage, and their sessions (slice 6 plan P-13, §6.8): one ends with its link and
 * holds nothing after, a client's own deadline is answered before it passes, and embedding work fits a frame.
 */
final class CoverageLinkTest {

    static final String N1 = "n@v1";

    @TempDir
    Path dir;

    static void notes(Engine e, String... before) {
        assertTrue(e.ddl(Ddl.createTable(TableDef.builder("note").column("text", ColumnType.TEXT).notNull().build()))
                .committed());
        for (String text : before) {
            note(e, text);
        }
        assertTrue(e.ddl(Ddl.createEmbedding(new EmbeddingDef(N1, List.of("note"), List.of("text"), ElementType.FLOAT32, 2,
                false, List.of(), null, EmbeddingState.BUILDING))).committed());
    }

    static void note(Engine e, String text) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("note", Row.of(text));
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
    }

    static void embedAll(Engine e, int count) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (CommitStream s = e.stream()) {
            for (int done = 0; done < count; ) {
                assertTrue(System.nanoTime() < end, done + " of " + count);
                for (EmbedWork w : e.take(N1, 100)) {
                    assertTrue(s.send(List.of(Write.embed(w, N1, Vec.float32(1, 2), null))).join().committed());
                    done++;
                }
                Thread.sleep(1);
            }
        }
    }

    @Test
    void aLostLinkEndsItsWaits() throws Exception {
        int port = ClientHost.freePort();
        try (Relay relay = new Relay(port)) {
            ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(),
                    "tcp:127.0.0.1:" + port, relay.address(), "--knowledge.session.resume=0s");
            Shard shard = l.server().shard();
            try (ClientEngine e = l.engine()) {
                notes(e);
                note(e, "one");
                CompletableFuture<Txn> begin = CompletableFuture.supplyAsync(() ->
                        e.begin(TxnOptions.snapshot().covering(N1)));
                PriorityLinkTest.until(() -> shard.coverageWaits() == 1, "the begin waits");
                assertFalse(begin.isDone());
                relay.refusing = true;
                relay.cut();
                PriorityLinkTest.until(() -> shard.coverageWaits() == 0, "it ended with its link");
                relay.refusing = false;
                PriorityLinkTest.until(() -> shard.coverageWaits() == 1, "the client asks again in its new session");
                assertFalse(begin.isDone());
                embedAll(e, 1);
                begin.get(30, TimeUnit.SECONDS).close();
                PriorityLinkTest.until(() -> shard.openTransactions() == 0, "it began once");
                e.begin(TxnOptions.snapshot().covering(N1)).close();
            }
        }
    }

    @Test
    void aClientHearsWhyBeforeItsOwnDeadline() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            notes(e, "one");                      // older than the version, so it cannot be active without its vector
            ClientEngine hasty = new ClientEngine(e.link(), () -> {
            }, 1_000, 100);
            String why = assertThrows(EngineException.class, () -> hasty.begin(TxnOptions.snapshot().covering(N1)))
                    .getMessage();
            assertTrue(why.contains("n@v1 is covered to"), why);
            assertEquals(0, l.server().shard().coverageWaits());
            // An activation that must wait is answered as one refused, by whoever asked and nobody else.
            Outcome o = e.ddl(Ddl.setEmbeddingState(N1, EmbeddingState.ACTIVE));
            assertTrue(o instanceof Outcome.ConstraintViolated c && c.constraint().contains("cannot be active"),
                    o::toString);
        }
    }

    /** More text than a frame holds: it comes in several answers, and none of it is leased and then left out. */
    @Test
    void workThatPassesAFrameComesInSeveralAnswers() throws Exception {
        String at = ClientHost.address("local");
        ClientHost.Linked l = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = l.engine()) {
            notes(e);
            int count = 24;
            for (int i = 0; i < count; i++) {
                note(e, (char) ('a' + i) + "x".repeat(4 << 20));
            }
            PriorityLinkTest.until(() -> e.coverage(N1).pending() == count, "all wait for a vector");
            int took = 0;
            int answers = 0;
            while (took < count) {
                List<EmbedWork> w = e.take(N1, 100);
                assertFalse(w.isEmpty(), "leased and never handed out after " + took);
                assertTrue(w.size() <= 4, w.size() + " in one answer");
                took += w.size();
                answers++;
            }
            assertEquals(count, took);
            assertTrue(answers >= count / 4, answers + " answers");
        }
    }
}
