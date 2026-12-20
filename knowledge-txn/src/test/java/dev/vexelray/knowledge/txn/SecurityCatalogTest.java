package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan §6.1: the security rows round-trip in format 1, and a row of another format, or with bytes after it, is
 * refused; a table's {@code $table} row, format 7, carries its owner and row security, and a format 6 row, as slice 5
 * wrote it, reads as owned by {@code $owner} without row security; a table's grants and policies are one key range.
 */
final class SecurityCatalogTest {

    static final TableDef PERSON = TableDef.builder("person").column("name", ColumnType.TEXT).notNull()
            .column("owner", ColumnType.TEXT).build();

    @Test
    void rolesRoundTrip() throws Exception {
        for (Role r : List.of(Role.user("ada"), Role.group("readers"),
                new Role("ops", true, true, Set.of(Privilege.ADMIN, Privilege.AUDIT_READ), 10, 3),
                Role.user("_u2").with(Privilege.TRUSTED_CLOCK, Privilege.COMMIT_PRIORITY,
                        Privilege.READ_UNCOMMITTED))) {
            byte[] row = SecurityCatalog.encodeRole(r);
            assertEquals(1, row[0]);
            assertEquals(r, SecurityCatalog.decodeRole(row));
        }
    }

    @Test
    void membershipsGrantsAndPoliciesRoundTrip() throws Exception {
        assertArrayEquals(new String[] {"ada", "readers"},
                SecurityCatalog.decodeMember(SecurityCatalog.encodeMember("ada", "readers")));
        for (Grant g : List.of(Grant.on("ada", Action.SELECT, "person"), Grant.on("ada", Action.UPDATE, "person", "name"),
                Grant.on("r", Action.DELETE, "t"))) {
            assertEquals(g, SecurityCatalog.decodeGrant(SecurityCatalog.encodeGrant(g, Role.OWNER)));
        }
        for (Policy p : List.of(
                Policy.of("person", "own", Action.SELECT, "(= owner (col $session role))", null),
                Policy.of("person", "audit", Action.SELECT, "(col $role auditors)", null).to("auditors", "ops"),
                Policy.of("person", "named", Action.INSERT, null, "(not (is-null name))"),
                Policy.of("person", "keep", Action.UPDATE, "(= owner (col $session role))", "(= owner \"x\")"))) {
            Policy canonical = SecurityCatalog.canonical(p);
            assertEquals(canonical, SecurityCatalog.decodePolicy(SecurityCatalog.encodePolicy(p)));
            assertEquals(canonical, SecurityCatalog.canonical(canonical), "the canonical form parses back to itself");
        }
    }

    @Test
    void anotherFormatOrTrailingBytesAreRefused() {
        byte[] role = SecurityCatalog.encodeRole(Role.user("ada"));
        byte[] two = role.clone();
        two[0] = 2;
        assertThrows(StoreCorruptedException.class, () -> SecurityCatalog.decodeRole(two));
        byte[] longer = Arrays.copyOf(role, role.length + 1);
        assertThrows(StoreCorruptedException.class, () -> SecurityCatalog.decodeRole(longer));
        byte[] grant = SecurityCatalog.encodeGrant(Grant.on("a", Action.SELECT, "t"), Role.OWNER);
        assertThrows(StoreCorruptedException.class,
                () -> SecurityCatalog.decodeGrant(Arrays.copyOf(grant, grant.length + 1)));
    }

    @Test
    void aTableCarriesItsOwnerAndRowSecurityInFormat7() throws Exception {
        Catalog.Table t = new Catalog.Table(16, PERSON, List.of(), 0, List.of(), "ada", true);
        byte[] row = Catalog.encode(t);
        assertEquals(7, row[0]);
        assertEquals(t, Catalog.decode(row));
        assertEquals(t.withRowSecurity(false), Catalog.decode(Catalog.encode(t.withRowSecurity(false))));
    }

    /**
     * A format 6 row, as slice 5 wrote it: format 7 is format 6 with the owner and the row security byte after, so
     * slice 5's row is format 7's without those, numbered 6.
     */
    @Test
    void aFormat6RowFromSlice5ReadsAsTheOwners() throws Exception {
        Catalog.Table t = new Catalog.Table(16, PERSON, List.of(), 0, List.of(), "ada", true);
        byte[] seven = Catalog.encode(t);
        int tail = 1 + "ada".length() + 1;
        byte[] six = Arrays.copyOf(seven, seven.length - tail);
        six[0] = 6;
        Catalog.Table read = Catalog.decode(six);
        assertEquals(Role.OWNER, read.owner());
        assertFalse(read.rowSecurity());
        assertEquals(PERSON, read.def());
    }

    @Test
    void aTablesGrantsAndPoliciesAreOneRange() {
        byte[][] range = SecurityCatalog.grantsOn("person");
        for (String table : List.of("person", "person2", "persons", "perso", "person\u0001", "a", "z")) {
            for (Grant g : List.of(Grant.on("ada", Action.SELECT, table), Grant.on("", Action.UPDATE, table, "x"))) {
                byte[] key = SecurityCatalog.grantKey(g);
                boolean in = Keys.compare(key, range[0]) >= 0 && Keys.compare(key, range[1]) < 0;
                assertEquals(table.equals("person"), in, g.toString());
            }
            byte[] policy = SecurityCatalog.policyKey(table, "p");
            byte[][] policies = SecurityCatalog.policiesOn("person");
            assertEquals(table.equals("person"),
                    Keys.compare(policy, policies[0]) >= 0 && Keys.compare(policy, policies[1]) < 0, table);
        }
    }
}
