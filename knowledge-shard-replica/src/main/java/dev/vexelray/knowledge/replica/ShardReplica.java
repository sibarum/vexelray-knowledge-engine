package dev.vexelray.knowledge.replica;

import dev.vexelray.knowledge.runtime.ReplicaStarter;
import dev.vexelray.knowledge.runtime.Replicator;
import dev.vexelray.knowledge.runtime.SessionsStarter;
import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.knowledge.wire.PeerAppend;
import dev.vexelray.knowledge.wire.PeerAppended;
import dev.vexelray.knowledge.wire.PeerAskPiece;
import dev.vexelray.knowledge.wire.PeerAskVote;
import dev.vexelray.knowledge.wire.PeerChallenge;
import dev.vexelray.knowledge.wire.PeerHello;
import dev.vexelray.knowledge.wire.PeerOffer;
import dev.vexelray.knowledge.wire.PeerPiece;
import dev.vexelray.knowledge.wire.PeerPing;
import dev.vexelray.knowledge.wire.PeerPong;
import dev.vexelray.knowledge.wire.PeerProof;
import dev.vexelray.knowledge.wire.PeerStandNow;
import dev.vexelray.knowledge.wire.PeerVoted;
import dev.vexelray.runtime.api.Accept;
import dev.vexelray.runtime.api.Connect;
import dev.vexelray.runtime.api.Spawn;
import dev.vexelray.runtime.api.VexelRuntime;
import dev.vexelray.runtime.host.Headless;

/**
 * The shard-replica runtime (slice R plan §6.3): one shard, its steps hosted by daemons, built from
 * {@link ShardStarter}. Not marked spawned: it runs alone too (R-9), and the server spawns it (§6.4). Its entry has a
 * module of its own because the runtime compiles one entry per compilation, a child's before its parent's;
 * {@code knowledge-server} depends on it, so the two are still one binary (R-3). {@code knowledge-shard-runtime} is
 * the library of parts it lists.
 *
 * <p>It answers clients (slice 5 plan §6.2, C-2): {@link SessionsStarter}'s sessions, at the accept end
 * {@code clients}, listening at the setting {@code accept.clients.address} ({@code tcp:<host>:<port>},
 * {@code uds:<path>} or {@code local:<name>}). Given to the server, the setting reaches the shard it spawns. Without
 * it the end listens on loopback TCP at a port the system picks, and logs which.
 *
 * <p>Its shard may be one of several replicas (slice 7 plan §6.5), if its store was formed as one: {@link ReplicaStarter}.
 * Then {@code accept.peers.address} is where the replicas with higher numbers reach it, {@code connect.below.addresses}
 * are those of the ones with lower numbers, and {@code knowledge.replica.key.file} is the key they share.
 */
@VexelRuntime(name = "shard", starters = {ShardStarter.class, ReplicaStarter.class, SessionsStarter.class})
@Accept(name = "clients", over = Spawn.Over.TCP, outbox = 4096, open = false)
@Accept(name = Replicator.PEERS, over = Spawn.Over.TCP, outbox = Replicator.OUTBOX)
@Connect(name = Replicator.BELOW, to = Replicator.PEERS, many = true, required = false, outbox = Replicator.OUTBOX,
        up = {PeerHello.class, PeerChallenge.class, PeerProof.class, PeerAskVote.class, PeerVoted.class,
                PeerAppend.class, PeerAppended.class, PeerStandNow.class, PeerOffer.class, PeerAskPiece.class,
                PeerPiece.class, PeerPing.class, PeerPong.class},
        down = {PeerHello.class, PeerChallenge.class, PeerProof.class, PeerAskVote.class, PeerVoted.class,
                PeerAppend.class, PeerAppended.class, PeerStandNow.class, PeerOffer.class, PeerAskPiece.class,
                PeerPiece.class, PeerPing.class, PeerPong.class})
public final class ShardReplica {

    private ShardReplica() {
    }

    public static void main(String[] args) {
        Headless.run(new ShardReplicaWiring(), args);
    }
}
