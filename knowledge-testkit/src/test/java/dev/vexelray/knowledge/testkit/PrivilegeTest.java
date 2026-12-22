package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.txn.Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W5, §1 item 7: the engine privileges honoured (A-13), each role's limits the tightest it inherits (A-18),
 * idempotency keys by role (A-17), and feeds refused under row security (A-16). Through the host, so the same checks
 * hold over a link; what needs the shard itself is skipped there.
 */
final class PrivilegeTest {

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine owner;
    Security security;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        owner = Hosts.open(io, EngineTest.SETTINGS, driver);
        security = owner.security();
        assertTrue(owner.ddl(Ddl.createTable(ITEM)).committed());
    }

    @AfterEach
    void close() {
        owner.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    void ok(SecurityChange change) {
        assertTrue(security.change(change).committed(), change.toString());
    }

    /** A login role with {@code privileges}, granted every action on {@code item}. */
    Engine as(String name, Privilege... privileges) {
        ok(new SecurityChange.CreateRole(Role.user(name).with(privileges)));
        for (Action a : Action.values()) {
            ok(new SecurityChange.AddGrant(Grant.on(name, a, "item")));
        }
        return Hosts.as(owner, name);
    }

    Timestamp now() {
        try (Txn t = owner.begin(TxnOptions.snapshot())) {
            return t.snapshot();
        }
    }

    @Test
    void aTrustedTransactionNeedsTrustedClockAndAPriorityOneCommitPriority() {
        Engine plain = as("plain");
        Engine clock = as("clock", Privilege.TRUSTED_CLOCK);
        Engine prior = as("prior", Privilege.COMMIT_PRIORITY);
        Timestamp at = now();              // after the roles: a transaction reads its access at its snapshot
        AccessDenied refused = assertThrows(AccessDenied.class, () -> plain.begin(TxnOptions.trustedAt(at)).close());
        assertTrue(refused.getMessage().contains("TRUSTED_CLOCK"), refused.getMessage());
        try (Txn t = clock.begin(TxnOptions.trustedAt(at))) {
            assertEquals(at, t.snapshot(), "its own snapshot, honoured");
        }
        TxnOptions priority = new TxnOptions(TxnOptions.snapshot().isolation(), null, false, true);
        for (Engine e : new Engine[]{plain, clock, prior}) {
            if (e == prior && e instanceof ShardEngine) {
                e.begin(priority).close();
                continue;
            }
            // Over a link, not built until slice 6's W3.
            EngineException x = assertThrows(EngineException.class, () -> e.begin(priority).close());
            assertTrue(x.getMessage().contains(e instanceof ShardEngine ? "COMMIT_PRIORITY" : "not built"),
                    x.getMessage());
        }
    }

    @Test
    void aRoleTakesTheTightestLimitOfTheRolesItIs() {
        ShardEngine in = Hosts.inProcess(owner);
        ok(new SecurityChange.CreateRole(Role.group("slow").limits(10, 3)));
        ok(new SecurityChange.CreateRole(Role.group("few").limits(0, 2)));
        ok(new SecurityChange.CreateRole(Role.user("ada").limits(50, 0)));
        ok(new SecurityChange.AddMember("ada", "slow"));
        ok(new SecurityChange.AddMember("ada", "few"));
        ok(new SecurityChange.CreateRole(Role.user("bob")));
        Access ada = in.shard().access("ada");
        assertEquals(10, ada.streamInflight());
        assertEquals(2, ada.sessionsMax());
        Access bob = in.shard().access("bob");
        assertEquals(0, bob.streamInflight(), "the engine's default");
        assertEquals(0, bob.sessionsMax(), "no limit");
    }

    @Test
    void anIdempotencyKeyIsItsRoles() throws Exception {
        ShardEngine in = Hosts.inProcess(owner);
        Engine ada = as("ada");
        Engine bob = as("bob");
        byte[] key = {1, 2, 3};
        Outcome first = commit(ada, key, "a");
        assertInstanceOf(Outcome.Committed.class, first);
        assertInstanceOf(Outcome.Duplicate.class, commit(ada, key, "a again"), "a resend of its own");
        Outcome bobs = commit(bob, key, "b");
        assertInstanceOf(Outcome.Committed.class, bobs, "the same bytes from another role are another key");
        assertEquals(Optional.of(first), in.shard().settle(key, "ada").get());
        assertEquals(Optional.of(bobs), in.shard().settle(key, "bob").get());
        assertEquals(Optional.empty(), in.shard().settle(key, Role.OWNER).get(), "the owner's key is its own too");
    }

    static Outcome commit(Engine e, byte[] key, String name) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("item", Row.of(name));
            return t.commit(CommitOptions.idempotencyKey(key));
        }
    }

    @Test
    void aFeedIsRefusedWhereRowSecurityAppliesToTheRole() {
        Engine reader = as("reader");
        ok(new SecurityChange.SetRowSecurity("item", true));
        ok(new SecurityChange.CreatePolicy(Policy.of("item", "all", Action.SELECT, "(= name name)", null)));
        FeedOptions items = new FeedOptions(Set.of("item"), null, false);
        AccessDenied x = assertThrows(AccessDenied.class, () -> reader.feed(items).close());
        assertTrue(x.getMessage().contains("row security on feeds is not built"), x.getMessage());
        owner.feed(items).close();
        ok(new SecurityChange.SetRowSecurity("item", false));
        reader.feed(items).close();
    }
}
