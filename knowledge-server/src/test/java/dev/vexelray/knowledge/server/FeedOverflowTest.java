package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.storage.io.DirectoryFileIO;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.wire.Changes;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Overflow;
import dev.vexelray.runtime.link.Peer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 5 plan C-9 with the runtime's G9: a record the client's link refused, reported as an {@code Overflow}, which the
 * server's {@code Feeds} hears. It ends the client's feeds and tells the client, which subscribes again from where it
 * reached, so its caller sees every commit once, in order. The test reports the overflow itself, as the accept end
 * would: the queue it fills holds 256 records, and a client in this process reads them faster than it is sent to.
 */
final class FeedOverflowTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("name", ColumnType.TEXT).notNull()
            .column("n", ColumnType.INT4)
            .build();

    @TempDir
    Path dir;

    static Timestamp commit(ClientEngine e, int n) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("item", Row.of("i" + n, n));
            Outcome o = t.commit(CommitOptions.none());
            return ((Outcome.Committed) o).commitTs();
        }
    }

    /** The commits the feed gives up to {@code last}, or all it gives within a minute. */
    static List<Timestamp> read(Changefeed feed, Timestamp last) {
        List<Timestamp> given = new ArrayList<>();
        long until = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        while (feed.position().compareTo(last) < 0 && System.nanoTime() < until) {
            if (feed.poll(Duration.ofMillis(50)) instanceof FeedEvent.Commit c) {
                given.add(c.commitTs());
            }
        }
        return given;
    }

    @Test
    void anOverflowEndsTheClientsFeedsAndItSubscribesAgainWithNoGap() throws Exception {
        String at = ClientHost.address(System.getProperty("knowledge.client.over", "local"));
        ClientHost.Linked linked = ClientHost.open(new DirectoryFileIO(dir), ShardSettings.defaults(), at, at);
        try (ClientEngine e = linked.engine()) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            LinkState joined = linked.serverRuntime().await(LinkState.TOPIC,
                    s -> s.runtime().startsWith("clients-") && s.state().equals(LinkState.CONNECTED),
                    Duration.ofSeconds(30));
            long id = Long.parseLong(joined.runtime().substring("clients-".length()));
            List<Timestamp> committed = new ArrayList<>();
            try (Changefeed feed = e.feed(FeedOptions.now())) {
                for (int n = 0; n < 20; n++) {
                    committed.add(commit(e, n));
                }
                assertEquals(committed, read(feed, committed.getLast()), "before the overflow");

                // what the runtime reports when this client's queue is full; the peer is known by its link's name
                linked.serverRuntime().publish(Overflow.TOPIC,
                        new Overflow(new Peer("clients", id, "?"), Changes.TOPIC.name(), Overflow.FULL, 1));
                long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
                int n = 20;
                while (e.link().resubscribed() == 0 && System.nanoTime() < until) {
                    committed.add(commit(e, n++));
                    if (feed.poll(Duration.ofMillis(20)) instanceof FeedEvent.Commit c) {
                        committed.remove(c.commitTs());
                    }
                }
                assertEquals(1, e.link().resubscribed(), "told its feed ended, the client subscribed again");
                List<Timestamp> after = new ArrayList<>();
                for (int k = 0; k < 20; k++) {
                    after.add(commit(e, n++));
                }
                List<Timestamp> want = new ArrayList<>(committed.subList(20, committed.size()));
                want.addAll(after);
                assertEquals(want, read(feed, after.getLast()), "after it, every commit once, in order");
                Thread.sleep(1_000);              // the server would tell it again within this, had it not heard
                assertEquals(1, e.link().resubscribed(), "unsubscribing stopped the server telling it again");
            }
        }
    }
}
