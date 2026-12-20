package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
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
import dev.vexelray.knowledge.txn.Shard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W1: roles, memberships, grants and row policies kept in the catalog and changed in process. Each change is
 * checked (who may make it, whether it is valid), survives a restart, and is read at a snapshot, so a grant applies to
 * transactions begun after it. Nothing here is enforced on reads and writes yet: that is W2 and W3.
 */
final class SecurityTest {

    static final TableDef DOC = TableDef.builder("doc")
            .column("title", ColumnType.TEXT).notNull()
            .column("owner", ColumnType.TEXT)
            .column("n", ColumnType.INT4)
            .build();

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    final List<LocalDriver> drivers = new ArrayList<>();

    ShardEngine open() throws IOException {
        LocalDriver d = new LocalDriver();
        drivers.add(d);
        Engine e = Hosts.open(io, EngineTest.SETTINGS, d);
        open.add(e);
        return Hosts.inProcess(e);
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        for (LocalDriver d : drivers) {
            if (d.failure() != null) {
                throw new AssertionError("a step failed", d.failure());
            }
        }
    }

    static void ok(Security s, SecurityChange change) {
        assertTrue(s.change(change).committed(), change.toString());
    }

    static ShardEngine withDoc(ShardEngine e) {
        assertTrue(e.ddl(Ddl.createTable(DOC)).committed());
        return e;
    }

    @Test
    void changesSurviveARestart() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada").with(Privilege.TRUSTED_CLOCK).limits(50, 2)));
        ok(s, new SecurityChange.CreateRole(Role.group("readers")));
        ok(s, new SecurityChange.AddMember("ada", "readers"));
        ok(s, new SecurityChange.AddGrant(Grant.on("readers", Action.SELECT, "doc")));
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.UPDATE, "doc", "n")));
        ok(s, new SecurityChange.CreatePolicy(
                Policy.of("doc", "own", Action.SELECT, "(= owner (col $session role))", null)));
        ok(s, new SecurityChange.SetRowSecurity("doc", true));
        e.close();

        Security after = open().security();
        assertEquals(Optional.of(Role.user("ada").with(Privilege.TRUSTED_CLOCK).limits(50, 2)), after.role("ada"));
        assertEquals(List.of(Role.user("ada").with(Privilege.TRUSTED_CLOCK).limits(50, 2), Role.group("readers")),
                after.roles());
        assertEquals(List.of("readers"), after.memberOf("ada"));
        assertEquals(List.of(Grant.on("ada", Action.UPDATE, "doc", "n")), after.grants("ada"));
        assertEquals(List.of(Grant.on("readers", Action.SELECT, "doc")), after.grants("readers"));
        assertEquals(List.of(Policy.of("doc", "own", Action.SELECT, "(= owner $session.role)", null)),
                after.policies("doc"));
        assertTrue(after.rowSecurity("doc"));
        assertEquals(Optional.of(Role.OWNER), after.owner("doc"));
        assertTrue(after.role(Role.OWNER).orElseThrow().privileges().contains(Privilege.ADMIN));
    }

    @Test
    void accessIsReadAtTheTransactionsSnapshot() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        Timestamp before;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            before = t.snapshot();
        }
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")));
        Timestamp after;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            after = t.snapshot();
        }
        ok(s, new SecurityChange.RemoveGrant(Grant.on("ada", Action.SELECT, "doc")));
        Timestamp revoked;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            revoked = t.snapshot();
        }
        Shard shard = e.shard();
        assertFalse(shard.access("ada", before).may(Action.SELECT, "doc"));
        assertTrue(shard.access("ada", after).may(Action.SELECT, "doc"));
        assertFalse(shard.access("ada", revoked).may(Action.SELECT, "doc"));
        assertThrows(EngineException.class, () -> shard.access("bob", after), "a role that does not exist");
    }

    @Test
    void membershipsMayNotCycle() throws IOException {
        Security s = open().security();
        for (String r : List.of("a", "b", "c")) {
            ok(s, new SecurityChange.CreateRole(Role.group(r)));
        }
        ok(s, new SecurityChange.AddMember("a", "b"));
        ok(s, new SecurityChange.AddMember("b", "c"));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddMember("c", "a")));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddMember("a", "a")));
        ok(s, new SecurityChange.AddMember("a", "b"));
        assertEquals(List.of("b"), s.memberOf("a"));
    }

    @Test
    void theLastAdminWhoMayLogInStays() throws IOException {
        Security s = open().security();
        ok(s, new SecurityChange.CreateRole(Role.group("admins").with(Privilege.ADMIN)));
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.AddMember("ada", "admins"));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.DropRole("ada")));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AlterRole(Role.user("ada").locked(true))));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.RemoveMember("ada", "admins")));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AlterRole(Role.group("admins"))));
        ok(s, new SecurityChange.CreateRole(Role.user("bob").with(Privilege.ADMIN)));
        ok(s, new SecurityChange.DropRole("ada"));
        assertEquals(List.of(), s.memberOf("ada"));
    }

    @Test
    void theEnginesNamesAreItsOwn() throws IOException {
        Security s = open().security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        assertThrows(IllegalArgumentException.class, () -> Role.user("$ada"), "only $owner begins with $");
        assertThrows(IllegalArgumentException.class, () -> Role.user("ada lovelace"));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreateRole(Role.user(Role.OWNER))));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddMember("ada", Role.OWNER)));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.DropRole(Role.OWNER)));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AlterRole(Role.user(Role.OWNER))));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreateRole(Role.user("ada"))),
                "a role that exists");
    }

    @Test
    void policiesMustType() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.group("auditors")));
        for (String bad : List.of("(= missing 1)", "(+ n 1)", "(col $role nobody)", "(= (col $session name) \"x\")",
                "(= owner")) {
            assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreatePolicy(
                    Policy.of("doc", "p", Action.SELECT, bad, null))), bad);
        }
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreatePolicy(
                Policy.of("doc", "p", Action.SELECT, "(> n 0)", null).to("nobody"))), "a role that does not exist");
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreatePolicy(
                Policy.of("nowhere", "p", Action.SELECT, "(> n 0)", null))), "a table that does not exist");
        ok(s, new SecurityChange.CreatePolicy(Policy.of("doc", "p", Action.SELECT,
                "(or (col $role auditors) (= owner (col $session role)))", null).to("auditors")));
        ok(s, new SecurityChange.CreatePolicy(Policy.of("doc", "w", Action.INSERT, null, "(>= n 0)")));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.CreatePolicy(
                Policy.of("doc", "p", Action.SELECT, "(> n 0)", null))), "a policy that exists");
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.DropRole("auditors")),
                "a role a policy names");
        ok(s, new SecurityChange.DropPolicy("doc", "p"));
        ok(s, new SecurityChange.DropRole("auditors"));
        assertEquals(List.of("w"), s.policies("doc").stream().map(Policy::name).toList());
    }

    @Test
    void grantsNameWhatExists() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddGrant(
                Grant.on("ada", Action.SELECT, "doc", "missing"))));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddGrant(
                Grant.on("bob", Action.SELECT, "doc"))));
        assertThrows(EngineException.class, () -> s.change(new SecurityChange.AddGrant(
                Grant.on("ada", Action.SELECT, "nowhere"))));
        assertThrows(IllegalArgumentException.class, () -> Grant.on("ada", Action.INSERT, "doc", "n"),
                "an insert on a column");
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")));
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")));
        assertEquals(1, s.grants("ada").size(), "giving a grant twice keeps one");
        ok(s, new SecurityChange.RemoveGrant(Grant.on("ada", Action.DELETE, "doc")));
    }

    /** A table dropped takes its grants and policies: one created later with its name starts with none. */
    @Test
    void droppingATableTakesItsGrantsAndPolicies() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        assertTrue(e.ddl(Ddl.createTable(TableDef.builder("doc2").column("n", ColumnType.INT4).build())).committed());
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")));
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc2")));
        ok(s, new SecurityChange.CreatePolicy(Policy.of("doc", "p", Action.SELECT, "(> n 0)", null)));
        ok(s, new SecurityChange.SetRowSecurity("doc", true));
        assertTrue(e.ddl(Ddl.dropTable("doc")).committed());
        assertEquals(List.of(Grant.on("ada", Action.SELECT, "doc2")), s.grants("ada"));
        assertEquals(List.of(), s.policies("doc"));
        withDoc(e);
        assertFalse(s.rowSecurity("doc"));
        assertFalse(e.shard().access("ada", now(e)).may(Action.SELECT, "doc"));
    }

    @Test
    void onlyAnAdminOrTheOwnerMayChangeThem() throws IOException {
        ShardEngine e = withDoc(open());
        Security s = e.security();
        Shard shard = e.shard();
        ok(s, new SecurityChange.CreateRole(Role.user("ada")));
        ok(s, new SecurityChange.CreateRole(Role.user("root").with(Privilege.ADMIN)));
        assertThrows(EngineException.class, () -> shard.secure(new SecurityChange.CreateRole(Role.user("x")), "ada"));
        EngineException hidden = assertThrows(EngineException.class, () -> shard.secure(
                new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")), "ada"));
        assertEquals("no table doc", hidden.getMessage(), "a table it may not see is absent (A-20)");
        ok(s, new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "doc")));
        EngineException seen = assertThrows(EngineException.class, () -> shard.secure(
                new SecurityChange.AddGrant(Grant.on("ada", Action.UPDATE, "doc")), "ada"));
        assertTrue(seen.getMessage().contains("needs ADMIN or ownership"), seen.getMessage());
        assertTrue(shard.secure(new SecurityChange.CreateRole(Role.user("x")), "root").committed());
        assertTrue(shard.secure(new SecurityChange.SetRowSecurity("doc", true), "root").committed());
    }

    @Test
    void rowSecurityIsAFlagOnTheTableOnly() throws IOException {
        ShardEngine e = withDoc(open());
        assertTrue(EntityTest.commit(e, t -> t.insert("doc", Row.of("a", "ada", 1))).committed());
        ok(e.security(), new SecurityChange.SetRowSecurity("doc", true));
        assertEquals(Optional.of(DOC), e.table("doc"), "the definition is unchanged");
        assertTrue(e.ddl(Ddl.addColumn("doc", "extra", ColumnType.TEXT)).committed());
        assertTrue(e.security().rowSecurity("doc"), "a schema change keeps it");
        assertEquals(Optional.of(Role.OWNER), e.security().owner("doc"));
        try (Txn t = e.begin(TxnOptions.snapshot());
             dev.vexelray.knowledge.api.RowCursor c = t.scan("doc")) {
            assertTrue(c.next(), "not enforced before W3");
        }
    }

    static Timestamp now(Engine e) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.snapshot();
        }
    }
}
