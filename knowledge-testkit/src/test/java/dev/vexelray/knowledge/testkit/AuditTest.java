package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.time.ManualClock;
import dev.vexelray.knowledge.txn.SecurityAuditSettings;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.txn.Step;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan §8's audit tests (A-14): each event leaves one record, a session's first use of a privilege is recorded
 * once, {@code AUDIT_READ} alone reads it, and records are pruned past the retention. Through the host, so the same
 * hold over a link; what needs the shard's clock is in process.
 */
final class AuditTest {

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine owner;
    Security security;
    Timestamp start;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        owner = Hosts.open(io, EngineTest.SETTINGS, driver);
        security = owner.security();
        assertTrue(owner.ddl(Ddl.createTable(PrivilegeTest.ITEM)).committed());
        start = now(owner);
    }

    @AfterEach
    void close() {
        owner.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Timestamp now(Engine e) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.snapshot();
        }
    }

    void ok(SecurityChange change) {
        assertTrue(security.change(change).committed(), change.toString());
    }

    /** The records since the test began about {@code role}, of {@code event}. */
    List<SecurityEvent> of(String role, String event) {
        return security.audit(start, Timestamp.MAX).stream()
                .filter(e -> e.role().equals(role) && e.event().equals(event)).toList();
    }

    @Test
    void eachChangeAndEachRefusalLeavesOneRecord() {
        ok(new SecurityChange.CreateRole(Role.user("ada")));
        ok(new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "item")));
        ok(new SecurityChange.CreateRole(Role.group("staff")));
        ok(new SecurityChange.AddMember("ada", "staff"));
        ok(new SecurityChange.RemoveGrant(Grant.on("ada", Action.SELECT, "item")));
        ok(new SecurityChange.DropRole("staff"));
        List<String> changes = security.audit(start, Timestamp.MAX).stream()
                .filter(e -> e.event().equals(SecurityEvent.CHANGE)).map(SecurityEvent::detail).toList();
        assertEquals(List.of("create role ada (login, privileges [], stream.inflight 0, sessions.max 0)",
                "grant SELECT on item to ada", "create role staff (no login, privileges [], stream.inflight 0,"
                        + " sessions.max 0)", "add member ada to staff", "revoke SELECT on item to ada",
                "drop role staff"), changes, "one record a change, in order");
        Engine ada = Hosts.as(owner, "ada");
        assertThrows(dev.vexelray.knowledge.api.EngineException.class,
                () -> ada.security().change(new SecurityChange.CreateRole(Role.group("x"))));
        List<SecurityEvent> refused = of("ada", SecurityEvent.CHANGE_REFUSED);
        assertEquals(1, refused.size(), refused.toString());
        assertTrue(refused.get(0).detail().startsWith("create role x"), refused.get(0).detail());
    }

    @Test
    void aSessionsFirstUseOfAPrivilegeIsRecordedOnce() {
        ok(new SecurityChange.CreateRole(Role.user("clock").with(Privilege.TRUSTED_CLOCK)));
        Engine clock = Hosts.as(owner, "clock");
        Timestamp at = now(owner);
        for (int i = 0; i < 3; i++) {
            clock.begin(TxnOptions.trustedAt(at)).close();
        }
        clock.begin(TxnOptions.snapshot()).close();
        List<SecurityEvent> used = of("clock", SecurityEvent.PRIVILEGE);
        assertEquals(1, used.size(), used.toString());
        assertEquals("TRUSTED_CLOCK", used.get(0).detail());
    }

    @Test
    void onlyAuditReadReadsTheAudit() {
        ok(new SecurityChange.CreateRole(Role.user("plain")));
        ok(new SecurityChange.CreateRole(Role.user("auditor").with(Privilege.AUDIT_READ)));
        ok(new SecurityChange.CreateRole(Role.group("auditors").with(Privilege.AUDIT_READ)));
        ok(new SecurityChange.CreateRole(Role.user("member")));
        ok(new SecurityChange.AddMember("member", "auditors"));
        Engine plain = Hosts.as(owner, "plain");
        AccessDenied x = assertThrows(AccessDenied.class, () -> plain.security().audit(start, Timestamp.MAX));
        assertTrue(x.getMessage().contains("AUDIT_READ"), x.getMessage());
        for (String role : List.of("auditor", "member")) {
            List<SecurityEvent> read = Hosts.as(owner, role).security().audit(start, Timestamp.MAX);
            assertTrue(read.stream().anyMatch(e -> e.detail().startsWith("create role plain")), read.toString());
            assertEquals(1, of(role, SecurityEvent.PRIVILEGE).size(), "its use of AUDIT_READ, recorded");
        }
    }

    /** Pruning and durability, on a shard of its own whose clock the test moves. */
    @Test
    void recordsAreKeptAcrossARestartAndPrunedPastTheRetention() throws IOException {
        if (!(owner instanceof dev.vexelray.knowledge.shard.ShardEngine)) {
            org.junit.jupiter.api.Assumptions.abort("the shard's clock is in process");
        }
        FaultyFileIO files = new FaultyFileIO();
        ManualClock clock = new ManualClock(1_000_000_000_000L);
        long retention = 60_000_000L;
        var settings = EngineTest.SETTINGS.with(clock).with(new SecurityAuditSettings(retention, false));
        Shard shard = Shard.open(files, settings);
        try {
            shard.audit().record("ada", null, SecurityEvent.LOGIN, "SCRAM-SHA-256");
            assertEquals(1, shard.audit().read(Timestamp.ZERO, Timestamp.MAX).size(), "read while still queued");
            step(shard, Step.SEQUENCER);
            clock.advance(retention / 2);
            shard.audit().record("bob", null, SecurityEvent.LOGIN, "SCRAM-SHA-256");
            step(shard, Step.SEQUENCER);
        } finally {
            shard.close();
        }
        shard = Shard.open(files, settings);
        try {
            assertEquals(List.of("ada", "bob"), roles(shard), "both durable");
            clock.advance(retention / 2 + 1);
            assertTrue(step(shard, Step.COMPACTOR), "the prune queued a deletion");
            step(shard, Step.SEQUENCER);
            assertEquals(List.of("bob"), roles(shard), "ada's is past the retention");
            assertTrue(!step(shard, Step.COMPACTOR) || roles(shard).equals(List.of("bob")));
        } finally {
            shard.close();
        }
        shard = Shard.open(files, settings);
        try {
            assertEquals(List.of("bob"), roles(shard), "the pruning durable");
        } finally {
            shard.close();
        }
    }

    static List<String> roles(Shard shard) {
        return shard.audit().read(Timestamp.ZERO, Timestamp.MAX).stream().map(SecurityEvent::role).toList();
    }

    static boolean step(Shard shard, String name) throws IOException {
        boolean any = false;
        for (Step s : shard.steps()) {
            if (s.name().equals(name)) {
                any |= s.step();
            }
        }
        return any;
    }
}
