package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan §8, C-11: the client's ID blocks, against a server played by hand. Each block asked for is a future the
 * test completes when it chooses, so what is asked for, and when, is exact.
 */
final class IdBlocksTest {

    /** The server: every block asked for, in order, answered by the test. */
    static final class Server {
        final List<CompletableFuture<List<Id>>> asked = new CopyOnWriteArrayList<>();
        final List<String> tables = new CopyOnWriteArrayList<>();
        private int next;

        CompletableFuture<List<Id>> ask(String table, int count) {
            CompletableFuture<List<Id>> f = new CompletableFuture<>();
            tables.add(table);
            asked.add(f);
            return f;
        }

        /** Waits until {@code n} blocks have been asked for. */
        void awaitAsked(int n) {
            while (asked.size() < n) {
                Thread.onSpinWait();
            }
        }

        /** Answers block {@code i} with {@code count} new IDs. */
        synchronized void answer(int i, int count) {
            List<Id> ids = new ArrayList<>();
            for (int k = 0; k < count; k++) {
                ids.add(Id.of(1_000, 7, 1, next++));
            }
            asked.get(i).complete(ids);
        }

        /** Answers block {@code i} as soon as it is asked for, from another thread. */
        void answerWhenAsked(int i, int count) {
            CompletableFuture.runAsync(() -> {
                awaitAsked(i + 1);
                answer(i, count);
            });
        }
    }

    @Test
    void aBlockIsAskedForAheadOnceHalfIsTakenAndNeverTwiceAtOnce() {
        Server server = new Server();
        IdBlocks blocks = new IdBlocks(server::ask, 8, 5_000);
        server.answerWhenAsked(0, 8);
        Set<Id> seen = new HashSet<>();
        assertTrue(seen.add(blocks.take("item")), "the first take waits for the first block");
        assertEquals(1, server.asked.size());
        for (int i = 0; i < 2; i++) {
            assertTrue(seen.add(blocks.take("item")));
        }
        assertEquals(1, server.asked.size(), "more than half left: nothing more asked for");
        assertTrue(seen.add(blocks.take("item")));
        assertEquals(2, server.asked.size(), "half left: the next block asked for");
        for (int i = 0; i < 4; i++) {
            assertTrue(seen.add(blocks.take("item")));
        }
        assertEquals(2, server.asked.size(), "not asked for again while it is on its way");
        server.answerWhenAsked(1, 8);
        assertTrue(seen.add(blocks.take("item")), "an empty block waits for the next");
        assertEquals(9, seen.size(), "every ID once");
        assertEquals(List.of("item", "item"), server.tables);
        assertEquals(2, blocks.asked());
    }

    @Test
    void eachTableHasItsOwnBlock() {
        Server server = new Server();
        IdBlocks blocks = new IdBlocks(server::ask, 4, 5_000);
        server.answerWhenAsked(0, 4);
        Id a = blocks.take("a");
        server.answerWhenAsked(1, 4);
        Id b = blocks.take("b");
        assertEquals(List.of("a", "b"), server.tables);
        assertTrue(b.compareTo(a) > 0);
    }

    @Test
    void aRefusedBlockIsThrownOnlyOnceNothingIsLeft() {
        Server server = new Server();
        IdBlocks blocks = new IdBlocks(server::ask, 4, 5_000);
        server.answerWhenAsked(0, 4);
        blocks.take("item");
        blocks.take("item");                    // half left: the next is asked for
        assertEquals(2, server.asked.size());
        server.asked.get(1).completeExceptionally(new EngineException("table item does not exist"));
        blocks.take("item");                    // refused, but IDs are left: not thrown, and asked for again
        assertEquals(3, server.asked.size());
        blocks.take("item");
        server.asked.get(2).completeExceptionally(new EngineException("table item does not exist"));
        EngineException e = assertThrows(EngineException.class, () -> blocks.take("item"));
        assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
    }

    @Test
    void aForgottenBlockIsAGap() {
        Server server = new Server();
        IdBlocks blocks = new IdBlocks(server::ask, 4, 5_000);
        server.answerWhenAsked(0, 4);
        Id first = blocks.take("item");
        blocks.forget();
        server.answerWhenAsked(1, 4);
        Id next = blocks.take("item");
        assertEquals(2, server.asked.size(), "a new block after forgetting");
        assertTrue(next.compareTo(first) > 0, "from the new block: the old one's IDs are left unused");
    }

    @Test
    void anEmptyBlockWaitsNoLongerThanItsDeadline() {
        Server server = new Server();
        IdBlocks blocks = new IdBlocks(server::ask, 4, 50);
        EngineException e = assertThrows(EngineException.class, () -> blocks.take("item"));
        assertTrue(e.getMessage().contains("no block of IDs within 50 ms"), e.getMessage());
    }
}
