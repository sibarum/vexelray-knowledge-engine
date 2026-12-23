package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.ShardSettings;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Stream;
import dev.vexelray.knowledge.wire.Streamed;
import dev.vexelray.knowledge.wire.Welcome;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.Peered;
import dev.vexelray.runtime.link.Peers;
import dev.vexelray.runtime.link.Runtimes;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A micro-commit that a session hears twice while the first is on its way. A client sends one again under its key as
 * its link comes back, and the runtime may have held the first copy for that link too, so with all a session may have
 * in flight the server hears more. That is no more of them: it refuses none, and answers each copy.
 */
final class ResentStreamTest {

    static final TableDef ITEM = TableDef.builder("item").column("n", ColumnType.INT4).notNull().build();
    static final int MOST = 10;
    static final Peer CLIENT = new Peer("clients", 7, "client");

    @Test
    void aCopyOfWhatIsInFlightTakesNoRoomAndIsAnswered() throws Exception {
        SlowFiles disk = new SlowFiles();
        SuiteShardWiring wiring = new SuiteShardWiring();
        String key = SuiteStarter.hand(disk, ShardSettings.defaults());
        Runtimes.Running r;
        try {
            r = Runtimes.of(wiring).hearing(Peers.to("clients", Welcome.TOPIC), Peers.to("clients", Streamed.TOPIC),
                    Peers.to("clients", Refused.TOPIC)).launch("--suite.shard=" + key,
                    "--accept.clients.address=" + ClientHost.address("local"), "--knowledge.stream.inflight=" + MOST);
        } finally {
            SuiteStarter.forget(key);
        }
        assertTrue(r.started());
        try {
            Shard shard = wiring.shard();
            assertTrue(shard.ddl(Ddl.createTable(ITEM)).committed());
            r.publish(Peers.from("clients", Hello.TOPIC), new Peered<>(CLIENT, new Hello(1, 30_000, "OWNER", "", null)));
            r.await(Peers.to("clients", Welcome.TOPIC), 1, Duration.ofSeconds(10));

            disk.forceMillis = 30_000;                  // until it is told to be quick, nothing is answered
            List<Stream> first = new ArrayList<>();
            for (int n = 0; n <= MOST; n++) {
                first.add(new Stream(100 + n, 30_000, ("key-" + n).getBytes(StandardCharsets.UTF_8), null,
                        List.of(Specs.write(Write.put("item", shard.ids("item", 1).getFirst(), Row.of(n)),
                                t -> ITEM.types()))));
            }
            Stream oneMore = first.removeLast();
            first.forEach(s -> send(r, s));
            for (int copy = 1; copy <= 2; copy++) {
                for (Stream s : first) {
                    send(r, new Stream(s.id() + 100 * copy, s.within(), s.key(), s.snapshot(), s.writes()));
                }
            }
            send(r, oneMore);
            List<?> refused = r.await(Peers.to("clients", Refused.TOPIC), 1, Duration.ofSeconds(10));
            assertEquals(List.of(oneMore.id()), refused.stream().map(m -> ((Refused) ((Peered<?>) m).message()).id())
                    .toList(), "only the one that is new is one too many: " + refused);

            disk.forceMillis = 0;
            Map<Long, Outcome> answered = new TreeMap<>();
            for (Object m : r.await(Peers.to("clients", Streamed.TOPIC), 3 * MOST, Duration.ofSeconds(10))) {
                Streamed s = (Streamed) ((Peered<?>) m).message();
                answered.put(s.id(), Specs.outcome(s.outcome()));
            }
            for (Stream s : first) {
                Outcome o = assertInstanceOf(Outcome.Committed.class, answered.get(s.id()));
                assertEquals(new Outcome.Duplicate(o), answered.get(s.id() + 100));
                assertEquals(new Outcome.Duplicate(o), answered.get(s.id() + 200));
            }
            // They take room no more, and one sent again later is answered the same.
            send(r, oneMore);
            send(r, new Stream(500, 30_000, first.getFirst().key(), null, first.getFirst().writes()));
            r.await(Peers.to("clients", Streamed.TOPIC), 3 * MOST + 2, Duration.ofSeconds(10));
            assertEquals(1, r.heard(Peers.to("clients", Refused.TOPIC)).size());
        } finally {
            disk.forceMillis = 0;
            assertEquals(0, r.stop());
        }
    }

    private static void send(Runtimes.Running r, Stream s) {
        r.publish(Peers.from("clients", Stream.TOPIC), new Peered<>(CLIENT, s));
    }
}
