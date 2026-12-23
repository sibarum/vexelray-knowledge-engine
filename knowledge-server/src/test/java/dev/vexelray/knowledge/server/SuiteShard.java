package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.runtime.SessionsStarter;
import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.knowledge.runtime.ReplicaStarter;
import dev.vexelray.knowledge.runtime.Replicator;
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

/**
 * The shard-replica runtime the suites run on (slice R plan W3): the shard's own starter, with {@link SuiteStarter}
 * giving it the suite's files and settings in place of the directory and settings it would read from its command line.
 * Everything else, the daemons, the wakes, the timer and the shard's opening and closing, is the production one.
 *
 * <p>It also holds the server's {@code Sessions} and an accept end named {@code clients}, at
 * {@code accept.clients.address}, which {@link ClientHost} connects a client runtime to (slice 5 plan W2). One runtime
 * serves both hosts because a compilation holds one runtime entry; {@link DaemonHost} connects no client, and its
 * sessions daemon waits idle. {@link ReplicaHost} runs three of them as the replicas of one shard (slice 7 plan W5).
 */
@VexelRuntime(name = "suite-shard", starters = {ShardStarter.class, ReplicaStarter.class, SuiteStarter.class,
        SessionsStarter.class})
@Accept(name = "clients", outbox = 4096, open = false)
@Accept(name = Replicator.PEERS, over = Spawn.Over.TCP, outbox = Replicator.OUTBOX)
@Connect(name = Replicator.BELOW, to = Replicator.PEERS, many = true, required = false, outbox = Replicator.OUTBOX,
        up = {PeerHello.class, PeerChallenge.class, PeerProof.class, PeerAskVote.class, PeerVoted.class,
                PeerAppend.class, PeerAppended.class, PeerStandNow.class, PeerOffer.class, PeerAskPiece.class,
                PeerPiece.class, PeerPing.class, PeerPong.class},
        down = {PeerHello.class, PeerChallenge.class, PeerProof.class, PeerAskVote.class, PeerVoted.class,
                PeerAppend.class, PeerAppended.class, PeerStandNow.class, PeerOffer.class, PeerAskPiece.class,
                PeerPiece.class, PeerPing.class, PeerPong.class})
final class SuiteShard {

    private SuiteShard() {
    }
}
