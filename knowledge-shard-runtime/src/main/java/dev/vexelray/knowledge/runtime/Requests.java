package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Alter;
import dev.vexelray.knowledge.wire.AskCoverage;
import dev.vexelray.knowledge.wire.Begin;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.EndPriority;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.Get;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Inspect;
import dev.vexelray.knowledge.wire.ReadAudit;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Priorities;
import dev.vexelray.knowledge.wire.Proof;
import dev.vexelray.knowledge.wire.Query;
import dev.vexelray.knowledge.wire.Register;
import dev.vexelray.knowledge.wire.Reparent;
import dev.vexelray.knowledge.wire.Scan;
import dev.vexelray.knowledge.wire.ScanIndex;
import dev.vexelray.knowledge.wire.ScanUnder;
import dev.vexelray.knowledge.wire.Secure;
import dev.vexelray.knowledge.wire.Settle;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.SpaceAt;
import dev.vexelray.knowledge.wire.Stream;
import dev.vexelray.knowledge.wire.Subscribe;
import dev.vexelray.knowledge.wire.TakeWork;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Unsubscribe;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;

import java.util.Map;

/**
 * What each request a client sends needs, and where that is checked (M6 plan §6.3). Every request but the login's
 * runs as the session's role, only once it has logged in (A-8), and the check is made where the engine in process
 * makes it, so a client is held to the same rules: the transaction for its reads and writes (W2, W3), the analyser
 * for a query, the catalog for schema and security changes. Nothing here grants anything; it names, so that a new
 * request is not added without saying what it needs. §9 guard 4 fails the build for a {@code Wire.UP} record not
 * named here.
 */
public final class Requests {

    private Requests() {
    }

    /** Each request, and what it needs. */
    public static final Map<Class<? extends Record>, String> PRIVILEGE = Map.ofEntries(
            Map.entry(Hello.class, "nothing: it begins the login; OWNER only over an in-VM end (A-12)"),
            Map.entry(Proof.class, "nothing: it ends the login, refused alike for any failure (A-19)"),
            Map.entry(Begin.class, "a role that may log in; the transaction takes its access at its snapshot (A-15);"
                    + " COMMIT_PRIORITY for a priority one, and a grant to write what it claims; to see the version it waits for"
                    + " (slice 6)"),
            Map.entry(Snapshot.class, "its own transaction"),
            Map.entry(Commit.class, "its own transaction; each write was checked as made"),
            Map.entry(Abandon.class, "its own transaction"),
            Map.entry(dev.vexelray.knowledge.wire.Received.class, "its own session"),
            Map.entry(dev.vexelray.knowledge.wire.Leave.class, "its own session"),
            Map.entry(Settle.class, "a key its role committed under (A-17, W5)"),
            Map.entry(Get.class, "SELECT on every column of the table, and row security (the transaction)"),
            Map.entry(Scan.class, "SELECT on every column of the table, and row security (the transaction)"),
            Map.entry(ScanIndex.class, "SELECT on every column of the index's table, and row security"),
            Map.entry(ScanUnder.class, "SELECT on the table, and to see the tables above (the transaction)"),
            Map.entry(Insert.class, "INSERT on the table, and CHECK; at an ID, UPDATE on the columns it changes"),
            Map.entry(Update.class, "UPDATE on the columns it changes, USING and CHECK (the transaction)"),
            Map.entry(Delete.class, "DELETE on the table, and USING (the transaction)"),
            Map.entry(Reparent.class, "UPDATE on the parent column (the transaction)"),
            Map.entry(Embed.class, "EMBED or UPDATE on the entity's table (A-4, the transaction)"),
            Map.entry(Unembed.class, "EMBED or UPDATE on the entity's table (A-4, the transaction)"),
            Map.entry(Vector.class, "SELECT on the entity's table, and row security (the transaction)"),
            Map.entry(SpaceAt.class, "SELECT on the space's table, which it sees (A-20)"),
            Map.entry(Query.class, "SELECT on each column it names, or every column for whole rows (the analyser)"),
            Map.entry(Explain.class, "what its query needs (the analyser)"),
            Map.entry(NextPage.class, "its own cursor"),
            Map.entry(CloseCursor.class, "its own cursor"),
            Map.entry(Alter.class, "ownership of the table it changes; any role may create one (A-22, the catalog)"),
            Map.entry(Register.class, "ownership of what it changes; any role may create (A-22, the catalog)"),
            Map.entry(Describe.class, "nothing: what the role may not see is answered as absent (A-20)"),
            Map.entry(Ids.class, "to see the table (A-20)"),
            Map.entry(Subscribe.class, "SELECT on every column of each table; none with row security (A-16)"),
            Map.entry(Unsubscribe.class, "its own feed"),
            Map.entry(Stream.class, "INSERT, UPDATE or DELETE by write, and CHECK; EMBED or UPDATE for a vector, and SELECT"
                    + " on its sources (the transaction)"),
            Map.entry(Secure.class, "ADMIN, or for its own password and tokens the role itself (A-23, the catalog)"),
            Map.entry(Inspect.class, "nothing: what the role may not see is answered as absent (A-20); others'"
                    + " tokens need ADMIN"),
            Map.entry(ReadAudit.class, "AUDIT_READ (A-14)"),
            Map.entry(Priorities.class, "ADMIN (slice 6)"),
            Map.entry(EndPriority.class, "ADMIN (slice 6)"),
            Map.entry(dev.vexelray.knowledge.wire.AskReplicas.class, "ADMIN (slice 7)"),
            Map.entry(dev.vexelray.knowledge.wire.HandOver.class, "ADMIN (slice 7)"),
            Map.entry(TakeWork.class, "EMBED or UPDATE on the version's tables, SELECT on its sources, and row security"
                    + " (slice 6, P-12)"),
            Map.entry(AskCoverage.class, "what taking work needs (slice 6)"));
}
