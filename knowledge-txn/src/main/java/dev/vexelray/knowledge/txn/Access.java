package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.AccessDenied;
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
    /** Each space's vector table to its entity table, made when first asked; one object per schema, so no race harms. */
    private volatile Map<String, String> vectorTables;
    /** {@link #visible()}, made when first asked. */
    private volatile Catalog.Schema visible;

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

    /**
     * The most micro-commits a session of it may have without an outcome: the tightest set on its role or any role it
     * is a member of, or 0 if none sets one, for the engine's default (A-18).
     */
    public int streamInflight() {
        return tightest(Role::streamInflight);
    }

    /** The most sessions it may have open at once, the tightest as {@link #streamInflight()}; 0 for no limit. */
    public int sessionsMax() {
        return tightest(Role::sessionsMax);
    }

    private int tightest(java.util.function.ToIntFunction<Role> limit) {
        int least = 0;
        for (String r : roles) {
            Role def = state.roles().get(r);
            int l = def == null ? 0 : limit.applyAsInt(def);
            if (l > 0 && (least == 0 || l < least)) {
                least = l;
            }
        }
        return least;
    }

    /** Its role's definition, or {@code null} for {@link Role#OWNER}. */
    public Role definition() {
        return state.roles().get(role);
    }

    /**
     * Whether it owns {@code table}: it holds {@code ADMIN}, or is the table's owner. False for no such table. A
     * space's vector table answers as its entity table, as everywhere here.
     */
    public boolean owns(String table) {
        Catalog.Table t = schema.byName().get(authority(table));
        return t != null && (admin() || roles.contains(t.owner()));
    }

    /** Whether it may take {@code action} on the whole of {@code table}: every column. */
    public boolean may(Action action, String table) {
        return owns(table) || granted(authority(table), action, "");
    }

    /**
     * Whether it may take {@code action} on {@code column} of {@code table}: a grant on the table, or, for
     * {@code SELECT} and {@code UPDATE}, one on the column.
     */
    public boolean may(Action action, String table, String column) {
        return may(action, table) || action.onColumns() && granted(authority(table), action, column);
    }

    /** Whether it may take some action on {@code table}: whether the table is visible to it (A-20). */
    public boolean sees(String table) {
        if (owns(table)) {
            return true;
        }
        Map<Action, Set<String>> on = grants.get(authority(table));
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

    /**
     * The table whose grants and owner stand for {@code table}'s: a space's vector table answers as the entity table it
     * holds the vectors of (A-4), and every other table as itself.
     */
    public String authority(String table) {
        Map<String, String> v = vectorTables;
        if (v == null) {
            v = new HashMap<>();
            for (dev.vexelray.knowledge.api.EmbeddingDef e : schema.embeddings().values()) {
                for (String t : e.tables()) {
                    v.put(e.storage(t), t);
                }
            }
            vectorTables = v;
        }
        return v.getOrDefault(table, table);
    }

    /** Whether it sees graph {@code g}: every table it names (A-4, A-20). */
    public boolean sees(dev.vexelray.knowledge.api.GraphDef g) {
        for (String n : g.nodes()) {
            if (!sees(n)) {
                return false;
            }
        }
        for (dev.vexelray.knowledge.api.GraphDef.Label l : g.labels()) {
            if (!sees(l.table())) {
                return false;
            }
        }
        return true;
    }

    /** Whether it sees space {@code e}: every table it applies to (A-4, A-20). */
    public boolean sees(dev.vexelray.knowledge.api.EmbeddingDef e) {
        for (String t : e.tables()) {
            if (!sees(t)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The schema as it sees it (A-20): the tables it sees, with the vector tables of the spaces it sees, and the graphs
     * and spaces it sees. What it plans queries against, so a name it may not see is absent there as anywhere.
     * {@code ADMIN} sees the whole schema.
     */
    public Catalog.Schema visible() {
        Catalog.Schema v = visible;
        if (v != null) {
            return v;
        }
        if (admin()) {
            v = schema;
        } else {
            Map<String, Catalog.Table> byName = new HashMap<>();
            Map<Integer, Catalog.Table> byId = new HashMap<>();
            for (Catalog.Table t : schema.byName().values()) {
                if (sees(t.def().name())) {
                    byName.put(t.def().name(), t);
                    byId.put(t.id(), t);
                }
            }
            Map<String, dev.vexelray.knowledge.api.GraphDef> graphs = new HashMap<>();
            schema.graphs().forEach((k, g) -> {
                if (sees(g)) {
                    graphs.put(k, g);
                }
            });
            Map<String, dev.vexelray.knowledge.api.EmbeddingDef> spaces = new HashMap<>();
            schema.embeddings().forEach((k, e) -> {
                if (sees(e)) {
                    spaces.put(k, e);
                }
            });
            v = new Catalog.Schema(Map.copyOf(byName), Map.copyOf(byId), Map.copyOf(graphs), Map.copyOf(spaces));
        }
        visible = v;
        return v;
    }

    /** The schema it was built from, whole: what the engine's own work (references, cascades) reads. */
    public Catalog.Schema schema() {
        return schema;
    }

    /** A refusal of what it may not do to an object it sees: "role R may not {@code what}". */
    public AccessDenied denied(String what) {
        return new AccessDenied("role " + role + " may not " + what);
    }

    /**
     * Refuses unless it may take {@code action} on each of {@code columns} of {@code table}; the whole table when
     * {@code columns} is empty.
     */
    public void require(Action action, String table, java.util.Collection<String> columns) {
        if (columns.isEmpty()) {
            if (!may(action, table)) {
                throw denied(verb(action) + " " + authority(table));
            }
            return;
        }
        for (String c : columns) {
            if (!may(action, table, c)) {
                throw denied(verb(action) + " " + authority(table) + "." + c);
            }
        }
    }

    /**
     * Refuses unless it may write the vectors of {@code table}'s entities: {@code EMBED} on it, or {@code UPDATE} (slice 6
     * plan P-12).
     */
    public void requireEmbed(String table) {
        if (!may(Action.EMBED, table) && !may(Action.UPDATE, table)) {
            throw denied("embed " + authority(table));
        }
    }

    /** Refuses unless it owns {@code table}. */
    public void requireOwner(String table) {
        if (!owns(table)) {
            throw denied("change " + authority(table) + ", which " + owner(table) + " owns");
        }
    }

    private String owner(String table) {
        Catalog.Table t = schema.byName().get(authority(table));
        return t == null ? "nobody" : t.owner();
    }

    private static String verb(Action action) {
        return switch (action) {
            case SELECT -> "read";
            case INSERT -> "insert into";
            case UPDATE -> "update";
            case DELETE -> "delete from";
            case EMBED -> "embed";
        };
    }

    /**
     * Which rows of {@code table} its {@code action} may reach (A-6): the {@code USING} predicates of the policies that
     * apply to it, OR'd, on the row before; for {@code INSERT}, which has none, its {@code CHECK}s. {@code null} if
     * every row passes: row security is off, or it bypasses it. With row security on and no policy, no row passes.
     */
    public java.util.function.Predicate<dev.vexelray.knowledge.api.Row> using(String table, Action action) {
        return test(table, action, false);
    }

    /**
     * Which rows {@code action} may leave in {@code table} (A-6): the {@code CHECK} predicates on the row after, OR'd;
     * an update's {@code USING} where it gives no {@code CHECK}. {@code null} if every row passes. Only
     * {@code INSERT} and {@code UPDATE} write a row after.
     */
    public java.util.function.Predicate<dev.vexelray.knowledge.api.Row> checking(String table, Action action) {
        return test(table, action, true);
    }

    /** The compiled tests, by table, action and side: one object per version, so compiling twice in a race is harmless. */
    private final Map<String, java.util.function.Predicate<dev.vexelray.knowledge.api.Row>> tests =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final java.util.function.Predicate<dev.vexelray.knowledge.api.Row> NONE = row -> false;

    private java.util.function.Predicate<dev.vexelray.knowledge.api.Row> test(String table, Action action,
                                                                             boolean after) {
        if (!rowSecured(table)) {
            return null;
        }
        String key = table + '\0' + action + '\0' + after;
        java.util.function.Predicate<dev.vexelray.knowledge.api.Row> t = tests.get(key);
        if (t == null) {
            t = compile(table, action, after);
            tests.put(key, t);
        }
        return t;
    }

    private java.util.function.Predicate<dev.vexelray.knowledge.api.Row> compile(String table, Action action,
                                                                                boolean after) {
        dev.vexelray.knowledge.api.TableDef def = schema.byName().get(table).def();
        dev.vexelray.knowledge.expr.Scope scope = SecurityChanges.policyScope(def, state);
        List<dev.vexelray.knowledge.expr.Compiled> compiled = new ArrayList<>();
        for (Policy p : policies(table, action)) {
            String predicate = after || action == Action.INSERT ? p.after() : p.using();
            if (predicate == null) {
                continue;
            }
            String what = "policy " + table + "." + p.name();
            try {
                compiled.add(dev.vexelray.knowledge.expr.Compiler.predicate(SecurityCatalog.parse(predicate, what),
                        scope));
            } catch (dev.vexelray.knowledge.expr.ExprException | IllegalArgumentException e) {
                // Checked when the policy was made, against the same table; a role it names cannot be dropped.
                throw new EngineException(what + " no longer compiles: " + e.getMessage(), e);
            }
        }
        if (compiled.isEmpty()) {
            return NONE;
        }
        String session = SecurityChanges.SESSION;
        String member = SecurityChanges.ROLE;
        return row -> {
            dev.vexelray.knowledge.expr.Bindings b = (source, column) -> source.equals(session) ? role
                    : source.equals(member) ? (Object) roles.contains(column)
                    : row.get(def.columnIndex(column));
            for (dev.vexelray.knowledge.expr.Compiled c : compiled) {
                try {
                    if (c.holds(b)) {
                        return true;
                    }
                } catch (dev.vexelray.knowledge.expr.EvalException e) {
                    // A policy that fails on a row (an overflow, a division by zero) does not let it through.
                }
            }
            return false;
        };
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
