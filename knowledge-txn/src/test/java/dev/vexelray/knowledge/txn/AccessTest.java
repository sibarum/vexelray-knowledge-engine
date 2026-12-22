package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W1: {@link Access} against a naive resolver. Random roles, memberships without cycles, privileges, tables
 * with owners, grants on tables and columns, and policies; for every role, every table, column and action, what
 * {@code Access} answers equals what the definitions of §6.1 and A-4 give by plain recursion.
 */
final class AccessTest {

    static final List<String> COLUMNS = List.of("a", "b", "c");

    @Test
    void accessEqualsTheNaiveResolver() {
        Random random = new Random(20261220);
        for (int round = 0; round < 400; round++) {
            World w = World.random(random);
            for (String role : w.allRoles()) {
                Access a = Access.of(role, w.schema, w.state);
                Set<String> roles = w.naiveRoles(role);
                assertEquals(roles, a.roles(), "the roles of " + role + " in round " + round);
                boolean admin = role.equals(Role.OWNER) || roles.stream().map(w.state.roles()::get)
                        .anyMatch(r -> r != null && r.privileges().contains(Privilege.ADMIN));
                assertEquals(admin, a.admin(), role);
                for (Privilege p : Privilege.values()) {
                    boolean held = admin || roles.stream().map(w.state.roles()::get)
                            .anyMatch(r -> r != null && r.privileges().contains(p));
                    assertEquals(held, a.holds(p), role + " " + p);
                }
                for (String table : w.schema.byName().keySet()) {
                    boolean owns = admin || roles.contains(w.schema.byName().get(table).owner());
                    assertEquals(owns, a.owns(table), role + " owns " + table);
                    assertEquals(owns, a.bypasses(table));
                    assertEquals(w.schema.byName().get(table).rowSecurity() && !owns, a.rowSecured(table));
                    boolean sees = owns;
                    for (Action action : Action.values()) {
                        boolean whole = owns || w.granted(roles, table, null, action);
                        assertEquals(whole, a.may(action, table), role + " " + action + " " + table);
                        sees |= whole;
                        for (String column : COLUMNS) {
                            boolean col = whole || action.onColumns() && w.granted(roles, table, column, action);
                            assertEquals(col, a.may(action, table, column),
                                    role + " " + action + " " + table + "." + column);
                            sees |= col;
                        }
                        List<Policy> expected = new ArrayList<>();
                        for (Policy p : w.state.policies(table)) {
                            if (p.action() == action && (p.roles().isEmpty()
                                    || p.roles().stream().anyMatch(roles::contains))) {
                                expected.add(p);
                            }
                        }
                        assertEquals(expected, a.policies(table, action), role + " policies " + table + " " + action);
                    }
                    assertEquals(sees, a.sees(table), role + " sees " + table);
                }
            }
        }
    }

    @Test
    void anUnknownRoleHasNoAccess() {
        World w = World.random(new Random(1));
        assertThrows(EngineException.class, () -> Access.of("nobody", w.schema, w.state));
    }

    @Test
    void theOwnerIsAdminWithoutARow() {
        Access a = Access.of(Role.OWNER, new Catalog.Schema(Map.of(), Map.of()), SecurityCatalog.State.EMPTY);
        assertTrue(a.admin());
        assertEquals(EnumSet.allOf(Privilege.class), a.privileges());
        assertFalse(a.owns("missing"), "no such table is owned");
    }

    @Test
    void aCycleInTheRowsStillEnds() {
        SecurityCatalog.State s = new SecurityCatalog.State(
                Map.of("x", Role.group("x"), "y", Role.group("y")),
                Map.of("x", Set.of("y"), "y", Set.of("x")), List.of(), Map.of());
        assertEquals(Set.of("x", "y"), Access.closure("x", s));
    }

    /** A random schema and security state. */
    record World(Catalog.Schema schema, SecurityCatalog.State state) {

        static World random(Random r) {
            int n = 1 + r.nextInt(7);
            List<String> names = new ArrayList<>();
            Map<String, Role> roles = new HashMap<>();
            for (int i = 0; i < n; i++) {
                String name = "r" + i;
                names.add(name);
                EnumSet<Privilege> privileges = EnumSet.noneOf(Privilege.class);
                for (Privilege p : Privilege.values()) {
                    if (r.nextInt(p == Privilege.ADMIN ? 8 : 4) == 0) {
                        privileges.add(p);
                    }
                }
                roles.put(name, new Role(name, r.nextBoolean(), r.nextInt(5) == 0, privileges, 0, 0));
            }
            // Memberships only from a later role to an earlier one: no cycles, as the engine refuses them.
            Map<String, Set<String>> memberOf = new HashMap<>();
            for (int i = 1; i < n; i++) {
                for (int j = 0; j < i; j++) {
                    if (r.nextInt(3) == 0) {
                        memberOf.computeIfAbsent(names.get(i), k -> new TreeSet<>()).add(names.get(j));
                    }
                }
            }
            Map<String, Catalog.Table> byName = new HashMap<>();
            Map<Integer, Catalog.Table> byId = new HashMap<>();
            int tables = 1 + r.nextInt(3);
            for (int t = 0; t < tables; t++) {
                TableDef def = TableDef.builder("t" + t).column("a", ColumnType.INT4).column("b", ColumnType.TEXT)
                        .column("c", ColumnType.INT8).build();
                String owner = r.nextInt(3) == 0 ? Role.OWNER : names.get(r.nextInt(n));
                Catalog.Table table = new Catalog.Table(16 + t, def, List.of(), 0, List.of(), owner, r.nextBoolean());
                byName.put(def.name(), table);
                byId.put(table.id(), table);
            }
            List<Grant> grants = new ArrayList<>();
            Set<Grant> seen = new HashSet<>();
            for (int g = r.nextInt(12); g > 0; g--) {
                Action action = Action.values()[r.nextInt(Action.values().length)];
                String column = action.onColumns() && r.nextBoolean() ? COLUMNS.get(r.nextInt(COLUMNS.size())) : null;
                Grant grant = new Grant(names.get(r.nextInt(n)), "t" + r.nextInt(tables), column, action);
                if (seen.add(grant)) {
                    grants.add(grant);
                }
            }
            grants.sort(SecurityCatalog.ORDER);
            Map<String, List<Policy>> policies = new HashMap<>();
            for (int p = r.nextInt(5); p > 0; p--) {
                String table = "t" + r.nextInt(tables);
                Set<String> to = new HashSet<>();
                if (r.nextBoolean()) {
                    to.add(names.get(r.nextInt(n)));
                }
                List<Action> of = java.util.Arrays.stream(Action.values()).filter(a -> a != Action.EMBED).toList();
                Action action = of.get(r.nextInt(of.size()));       // EMBED has no policies
                String using = action == Action.INSERT ? null : "(> a 0)";
                String check = action == Action.INSERT ? "(> a 0)" : null;
                List<Policy> on = policies.computeIfAbsent(table, k -> new ArrayList<>());
                on.add(new Policy(table, "p" + on.size(), action, using, check, to));
            }
            return new World(new Catalog.Schema(byName, byId),
                    new SecurityCatalog.State(roles, memberOf, grants, policies));
        }

        List<String> allRoles() {
            List<String> all = new ArrayList<>(new TreeSet<>(state.roles().keySet()));
            all.add(Role.OWNER);
            return all;
        }

        /** The role and the roles it is a member of, by recursion. */
        Set<String> naiveRoles(String role) {
            Set<String> out = new HashSet<>();
            out.add(role);
            for (String r : state.memberOf(role)) {
                out.addAll(naiveRoles(r));
            }
            return out;
        }

        boolean granted(Set<String> roles, String table, String column, Action action) {
            for (Grant g : state.grants()) {
                if (roles.contains(g.role()) && g.table().equals(table) && g.action() == action
                        && java.util.Objects.equals(g.column(), column)) {
                    return true;
                }
            }
            return false;
        }
    }
}
