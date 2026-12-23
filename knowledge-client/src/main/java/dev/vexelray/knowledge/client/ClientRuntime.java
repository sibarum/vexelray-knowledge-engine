package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Alter;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Begin;
import dev.vexelray.knowledge.wire.Challenge;
import dev.vexelray.knowledge.wire.Changes;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Inspect;
import dev.vexelray.knowledge.wire.Inspected;
import dev.vexelray.knowledge.wire.ReadAudit;
import dev.vexelray.knowledge.wire.Audited;
import dev.vexelray.knowledge.wire.Secure;
import dev.vexelray.knowledge.wire.Priorities;
import dev.vexelray.knowledge.wire.PriorityList;
import dev.vexelray.knowledge.wire.AskReplicas;
import dev.vexelray.knowledge.wire.ReplicaList;
import dev.vexelray.knowledge.wire.Proof;
import dev.vexelray.knowledge.wire.Welcome;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.EndPriority;
import dev.vexelray.knowledge.wire.HandOver;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.FeedLost;
import dev.vexelray.knowledge.wire.Get;
import dev.vexelray.knowledge.wire.Got;
import dev.vexelray.knowledge.wire.IdBlock;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Inserted;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Planned;
import dev.vexelray.knowledge.wire.Query;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Register;
import dev.vexelray.knowledge.wire.Reparent;
import dev.vexelray.knowledge.wire.Scan;
import dev.vexelray.knowledge.wire.ScanIndex;
import dev.vexelray.knowledge.wire.ScanUnder;
import dev.vexelray.knowledge.wire.Settle;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.SpaceAt;
import dev.vexelray.knowledge.wire.Stream;
import dev.vexelray.knowledge.wire.Streamed;
import dev.vexelray.knowledge.wire.Subscribe;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Unsubscribe;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;
import dev.vexelray.knowledge.wire.AskCoverage;
import dev.vexelray.knowledge.wire.CoverageFound;
import dev.vexelray.knowledge.wire.TakeWork;
import dev.vexelray.knowledge.wire.Received;
import dev.vexelray.knowledge.wire.Leave;
import dev.vexelray.knowledge.wire.WorkList;
import dev.vexelray.knowledge.wire.Watermark;
import dev.vexelray.runtime.api.Connect;
import dev.vexelray.runtime.api.VexelRuntime;

/**
 * The client runtime (slice 5 plan §6.3, C-3): one daemon, {@link ClientLink}, and a connect end named {@code server}
 * to a server's accept end named {@code clients}, at the setting {@code connect.server.address}. Its lists are the
 * requests and replies of {@code Wire.UP} and {@code Wire.DOWN} that W2 to W5 carry.
 */
@VexelRuntime(name = "client", starters = ClientStarter.class)
@Connect(name = ClientLink.END, to = "clients", outbox = 4096,
        up = {Hello.class, Proof.class, Secure.class, Inspect.class, ReadAudit.class, Begin.class, Snapshot.class, Commit.class, Abandon.class, Get.class, Insert.class, Update.class,
                Delete.class, Reparent.class, Embed.class, Unembed.class, Vector.class, SpaceAt.class, Scan.class,
                ScanIndex.class, ScanUnder.class, Query.class, NextPage.class, CloseCursor.class, Explain.class,
                Alter.class, Register.class, Describe.class, Ids.class, Settle.class, Stream.class, Subscribe.class,
                Unsubscribe.class, Priorities.class, EndPriority.class, TakeWork.class, AskCoverage.class,
                AskReplicas.class, Received.class, Leave.class, HandOver.class},
        down = {Challenge.class, Welcome.class, Inspected.class, Audited.class, Done.class, Began.class, Got.class, Inserted.class, Page.class, Planned.class, VectorFound.class,
                Ended.class, Described.class, IdBlock.class, Streamed.class, Refused.class, Changes.class, Watermark.class,
                FeedLost.class, PriorityList.class, WorkList.class, CoverageFound.class,
                ReplicaList.class})
public final class ClientRuntime {

    private ClientRuntime() {
    }
}
