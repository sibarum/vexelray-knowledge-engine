package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan §1 item 5, C-9, over a link: a client that reads its feed slower than the feed comes. Nobody reads the
 * feed while {@link #COMMITS} micro-commits are streamed, far more than the client queues ({@code ClientChangefeed}'s
 * buffer) or the client's link holds. The server never waits for it: the client drops the feed, or sees a record
 * missing, and once it is read subscribes again from the log. Read afterwards, the feed gives every commit, once, in
 * order.
 */
final class SlowFeedTest {

    static final int COMMITS = Integer.getInteger("knowledge.feed.commits", 30_000);

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    @TempDir
    Path dir;

    @Test
    void aFeedReadSlowerThanItComesIsTakenUpAgainWithNoGapAndNoRepeat() throws Exception {
        String at = ClientHost.address(System.getProperty("knowledge.client.over", "local"));
        try (ClientEngine e = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at).engine()) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            List<Timestamp> committed = new ArrayList<>();
            try (Changefeed feed = e.feed(FeedOptions.now()); CommitStream s = e.stream()) {
                List<CompletableFuture<Outcome>> outcomes = new ArrayList<>();
                for (int i = 0; i < COMMITS; i++) {
                    outcomes.add(s.send(List.of(Write.put("item", s.newId("item"), Row.of("i" + i, i)))));
                }
                for (CompletableFuture<Outcome> o : outcomes) {
                    committed.add(((Outcome.Committed) o.join()).commitTs());
                }
                committed.sort(null);
                Thread.sleep(500);                 // what the server sends meanwhile piles up, unread
                List<Timestamp> given = new ArrayList<>();
                long until = System.nanoTime() + 120_000_000_000L;
                while (feed.position().compareTo(committed.getLast()) < 0 && System.nanoTime() < until) {
                    if (feed.poll(Duration.ofMillis(100)) instanceof FeedEvent.Commit c) {
                        given.add(c.commitTs());
                    }
                }
                System.out.println("[slow feed] " + COMMITS + " commits, " + given.size() + " given, subscribing again "
                        + e.link().resubscribed() + " times");
                assertEquals(committed, given, "every commit once, in order");
                assertTrue(e.link().resubscribed() > 0, "the feed fell behind and was taken up again");
            }
        }
    }
}
