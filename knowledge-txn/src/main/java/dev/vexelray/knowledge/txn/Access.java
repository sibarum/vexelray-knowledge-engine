package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one role may do at one snapshot (M6 plan §6.1): the roles it is, by membership; its engine privileges; its
 * grants; and the row policies that apply to it. Built from the schema and the security state at a transaction's
 * snapshot, so a revoke applies to transactions begun after it commits (A-15).
 *
 * <ul>
 *   <li>A role is itself and every role it is a member of, directly or through others, and holds what each holds.</li>
 *   <li>{@link Privilege#ADMIN} holds every privilege, may take every action on every table and column, owns every
 *       table, and bypasses row security.</li>
 *   <li>A table's owner, or a member of it, may take every action on it and bypasses its row security.</li>
 *   <li>Otherwise a grant on the table allows its action on every column; a grant on a column, on that column.</li>
 * </ul>
 */
public final class Access {

    private final String role;
    private final Set<String> roles;
    private final Set<Privilege> privileges;
    private final Catalog.Schema schema;
    private final SecurityCatalog.State state;
    /** Each table's grants to these roles: by action, the columns granted, {@code ""} for the whole table. */
    private final Map<String, Map<Action, Set<String>>> grants;

    private Access(String role, Set<String> roles, Set<Privilege> privileges, Catalog.Schema schema,
                   SecurityCatalog.State state, Map<String, Map<Action, Set<String>>> grants) {
        this.role = role;
        this.roles = roles;
        this.privileges = privileges;
        this.schema = schema;
        this.state = state;
        this.grants = grants;
    }

    /**
     * What {@code role} may do under {@code schema} and {@code state}.
     *
     * @throws EngineException if there is no such role
     */
    public static Access of(String role, Catalog.Schema schema, SecurityCatalog.State state) {
        if (!state.exists(role)) {
            throw new EngineException("no role " + role);
        }
        Set<String> roles = closure(role, state);
        Set<Privilege> privileges = EnumSet.noneOf(Privilege.class);
        for (String r : roles) {
            if (r.equals(Role.OWNER)) {
                privileges.add(Privilege.ADMIN);
            } else {
                Role def = state.roles().get(r);
                if (def != null) {
                    privileges.addAll(def.privileges());
                }
            }
        }
        if (privileges.contains(Privilege.ADMIN)) {
            privileges.addAll(EnumSet.allOf(Privilege.class));
        }
        Map<String, Map<Action, Set<String>>> grants = new HashMap<>();
        for (Grant g : state.grants()) {
            if (roles.contains(g.role())) {
                grants.computeIfAbsent(g.table(), t -> new EnumMap<>(Action.class))
                        .computeIfAbsent(g.action(), a -> new HashSet<>())
                        .add(g.column() == null ? "" : g.column());
            }
        }
        return new Access(role, Collections.unmodifiableSet(roles), Collections.unmodifiableSet(privileges), schema,
                state, grants);
    }

    /**
     * {@code role} and every role it is a member of, directly or through others. Memberships have no cycles, but a
     * visited set keeps this finite whatever the rows say.
     */
    static Set<String> closure(String role, SecurityCatalog.State state) {
        Set<String> seen = new HashSet<>();
        Deque<String> todo = new ArrayDeque<>();
        todo.add(role);
        while (!todo.isEmpty()) {
            String r = todo.poll();
            if (seen.add(r)) {
                todo.addAll(state.memberOf(r));
            }
        }
        return seen;
    }

    /** The role this is for: a session's login role. */
    public String role() {
        return role;
    }

    /** The roles it is: itself and every role it is a member of. */
    public Set<String> roles() {
        return roles;
    }

    /** Whether it is {@code name}, directly or by membership: what a policy's {@code $role.<name>} reads. */
    public boolean is(String name) {
        return roles.contains(name);
    }

    /** The engine privileges it holds, every one if it holds {@code ADMIN}. */
    public Set<Privilege> privileges() {
        return privileges;
    }

    public boolean holds(Privilege p) {
        return privileges.contains(p);
    }

    public boolean admin() {
        return holds(Privilege.ADMIN);
    }

    /** Its role's definition, or {@code null} for {@link Role#OWNER}. */
    public Role definition() {
        return state.roles().get(role);
    }

    /** Whether it owns {@code table}: it holds {@code ADMIN}, or is the table's owner. False for no such table. */
    public boolean owns(String table) {
        Catalog.Table t = schema.byName().get(table);
        return t != null && (admin() || roles.contains(t.owner()));
    }

    /** Whether it may take {@code action} on the whole of {@code table}: every column. */
    public boolean may(Action action, String table) {
        return owns(table) || granted(table, action, "");
    }

    /**
     * Whether it may take {@code action} on {@code column} of {@code table}: a grant on the table, or, for
     * {@code SELECT} and {@code UPDATE}, one on the column.
     */
    public boolean may(Action action, String table, String column) {
        return may(action, table) || action.onColumns() && granted(table, action, column);
    }

    /** Whether it may take some action on {@code table}: whether the table is visible to it (A-20). */
    public boolean sees(String table) {
        if (owns(table)) {
            return true;
        }
        Map<Action, Set<String>> on = grants.get(table);
        return on != null && !on.isEmpty();
    }

    private boolean granted(String table, Action action, String column) {
        Map<Action, Set<String>> on = grants.get(table);
        if (on == null) {
            return false;
        }
        Set<String> columns = on.get(action);
        return columns != null && columns.contains(column);
    }

    /** Whether it bypasses {@code table}'s row security: it holds {@code ADMIN} or owns the table. */
    public boolean bypasses(String table) {
        return owns(table);
    }

    /** Whether {@code table}'s rows are filtered for it: row security is on, and it does not bypass it. */
    public boolean rowSecured(String table) {
        Catalog.Table t = schema.byName().get(table);
        return t != null && t.rowSecurity() && !bypasses(table);
    }

    /**
     * The policies on {@code table} for {@code action} that apply to it: those for every role, and those naming a
     * role it is. Empty when row security is on means no row (A-6).
     */
    public List<Policy> policies(String table, Action action) {
        List<Policy> out = new ArrayList<>();
        for (Policy p : state.policies(table)) {
            if (p.action() == action && (p.roles().isEmpty() || !Collections.disjoint(p.roles(), roles))) {
                out.add(p);
            }
        }
        return out;
    }

    @Override
    public String toString() {
        return "access of " + role + " " + new java.util.TreeSet<>(roles) + " " + privileges;
    }
}
