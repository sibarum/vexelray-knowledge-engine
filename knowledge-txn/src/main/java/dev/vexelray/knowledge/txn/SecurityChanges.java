package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.ScramVerifier;
import dev.vexelray.knowledge.api.security.TokenInfo;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.Scope;
import dev.vexelray.knowledge.storage.log.CommitRecord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A security change checked and turned into writes (M6 plan §6.1): who may make it, whether it is valid against the
 * schema and the security state at its snapshot, and the rows it writes, with the guards that make a concurrent change
 * it depends on conflict with it.
 *
 * <ul>
 *   <li>Roles and memberships need {@code ADMIN}. Grants, policies and row security on a table need {@code ADMIN} or
 *       its ownership.</li>
 *   <li>{@link Role#OWNER} and every name beginning with {@code $} are the engine's: never created, changed, dropped or
 *       made a member.</li>
 *   <li>No change may leave no role that may log in with {@code ADMIN}, where one had: a store would have no way in
 *       over a link (M6 plan §11). Embedded and in process, {@code $owner} can always set it right.</li>
 *   <li>Every change guards {@code $role} and {@code $member}, so two that together make a cycle, or drop the last
 *       admin, cannot both commit. One on a table guards its {@code $table} row, so it conflicts with the table's drop,
 *       which guards the table's grants and policies in turn.</li>
 * </ul>
 */
final class SecurityChanges {

    /**
     * What a change writes and guards; {@code null} writes when it changes nothing, as giving a grant that exists.
     */
    record Planned(List<CommitRecord.Write> writes, List<CommitRequest.ReadItem> guards) {
    }

    private SecurityChanges() {
    }

    /**
     * Checks {@code change}, made by {@code by}, against {@code schema} and {@code state}.
     *
     * @throws EngineException if it is not allowed or not valid
     */
    static Planned plan(SecurityChange change, Access by, Catalog.Schema schema, SecurityCatalog.State state) {
        return plan(change, by, schema, state, Credentials.NONE, 0);
    }

    /**
     * What {@link #plan} reads of {@code $credential} at the change's snapshot: only the changes to credentials, and a
     * role's drop, read it.
     */
    interface Credentials {
        /** Every token. */
        List<CredentialCatalog.Token> tokens();

        /** Whether {@code role} has a password. */
        boolean hasPassword(String role);

        Credentials NONE = new Credentials() {
            @Override
            public List<CredentialCatalog.Token> tokens() {
                return List.of();
            }

            @Override
            public boolean hasPassword(String role) {
                return false;
            }
        };
    }

    /**
     * {@link #plan}, with the credentials at the change's snapshot, and its wall time in microseconds, which a token is
     * made at.
     */
    static Planned plan(SecurityChange change, Access by, Catalog.Schema schema, SecurityCatalog.State state,
                        Credentials credentials, long nowMicros) {
        List<CommitRecord.Write> writes = new ArrayList<>();
        List<CommitRequest.ReadItem> guards = new ArrayList<>();
        guards.add(new CommitRequest.RangeRead(SystemObjects.ROLE, new byte[0], null));
        guards.add(new CommitRequest.RangeRead(SystemObjects.MEMBER, new byte[0], null));
        switch (change) {
            case SecurityChange.CreateRole(Role role) -> {
                admin(by, "create role " + role.name());
                userRole(role.name());
                if (state.exists(role.name())) {
                    throw new EngineException("role " + role.name() + " exists");
                }
                writes.add(new CommitRecord.Write(SystemObjects.ROLE, SecurityCatalog.roleKey(role.name()),
                        SecurityCatalog.encodeRole(role)));
                lastAdmin(state, with(state, role, null, null));
            }
            case SecurityChange.AlterRole(Role role) -> {
                admin(by, "alter role " + role.name());
                userRole(role.name());
                Role old = existing(state, role.name());
                if (old.equals(role)) {
                    return new Planned(null, guards);
                }
                writes.add(new CommitRecord.Write(SystemObjects.ROLE, SecurityCatalog.roleKey(role.name()),
                        SecurityCatalog.encodeRole(role)));
                lastAdmin(state, with(state, role, null, null));
            }
            case SecurityChange.DropRole(String name) -> {
                admin(by, "drop role " + name);
                userRole(name);
                existing(state, name);
                for (Catalog.Table t : schema.byName().values()) {
                    if (t.owner().equals(name)) {
                        throw new EngineException("role " + name + " owns table " + t.def().name()
                                + "; drop the table first");
                    }
                }
                state.policies().values().stream().flatMap(List::stream).filter(p -> p.roles().contains(name))
                        .findFirst().ifPresent(p -> {
                            throw new EngineException("policy " + p.table() + "." + p.name() + " names role " + name
                                    + "; drop or change it first");
                        });
                guards.add(new CommitRequest.RangeRead(SystemObjects.TABLE, new byte[0], null));
                guards.add(new CommitRequest.RangeRead(SystemObjects.GRANT, new byte[0], null));
                guards.add(new CommitRequest.RangeRead(SystemObjects.POLICY, new byte[0], null));
                writes.add(CommitRecord.Write.delete(SystemObjects.ROLE, SecurityCatalog.roleKey(name)));
                state.memberOf().forEach((member, roles) -> {
                    for (String r : roles) {
                        if (member.equals(name) || r.equals(name)) {
                            writes.add(CommitRecord.Write.delete(SystemObjects.MEMBER,
                                    SecurityCatalog.memberKey(member, r)));
                        }
                    }
                });
                for (Grant g : state.grants()) {
                    if (g.role().equals(name)) {
                        writes.add(CommitRecord.Write.delete(SystemObjects.GRANT, SecurityCatalog.grantKey(g)));
                    }
                }
                guards.add(new CommitRequest.RangeRead(SystemObjects.CREDENTIAL, new byte[0], null));
                if (credentials.hasPassword(name)) {
                    writes.add(CommitRecord.Write.delete(SystemObjects.CREDENTIAL, CredentialCatalog.passwordKey(name)));
                }
                for (CredentialCatalog.Token t : credentials.tokens()) {
                    if (t.info().role().equals(name)) {
                        writes.add(CommitRecord.Write.delete(SystemObjects.CREDENTIAL,
                                CredentialCatalog.tokenKey(t.info().id())));
                    }
                }
                lastAdmin(state, with(state, null, name, null));
            }
            case SecurityChange.AddMember(String member, String role) -> {
                admin(by, "make " + member + " a member of " + role);
                userRole(member);
                userRole(role);
                existing(state, member);
                existing(state, role);
                if (member.equals(role)) {
                    throw new EngineException("role " + role + " cannot be a member of itself");
                }
                if (state.memberOf(member).contains(role)) {
                    return new Planned(null, guards);
                }
                if (Access.closure(role, state).contains(member)) {
                    throw new EngineException("role " + role + " is already a member of " + member
                            + ", directly or through others: a cycle");
                }
                writes.add(new CommitRecord.Write(SystemObjects.MEMBER, SecurityCatalog.memberKey(member, role),
                        SecurityCatalog.encodeMember(member, role)));
            }
            case SecurityChange.RemoveMember(String member, String role) -> {
                admin(by, "remove " + member + " from " + role);
                if (!state.memberOf(member).contains(role)) {
                    return new Planned(null, guards);
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.MEMBER, SecurityCatalog.memberKey(member, role)));
                lastAdmin(state, with(state, null, null, new String[] {member, role}));
            }
            case SecurityChange.AddGrant(Grant g) -> {
                Catalog.Table t = onTable(by, schema, g.table(), "grant on");
                userRole(g.role());
                existing(state, g.role());
                if (g.column() != null && !t.def().hasColumn(g.column())) {
                    throw new EngineException("table " + g.table() + " has no column " + g.column());
                }
                guards.add(new CommitRequest.KeyRead(SystemObjects.TABLE, t.catalogKey()));
                if (state.grants().contains(g)) {
                    return new Planned(null, guards);
                }
                writes.add(new CommitRecord.Write(SystemObjects.GRANT, SecurityCatalog.grantKey(g),
                        SecurityCatalog.encodeGrant(g, by.role())));
            }
            case SecurityChange.RemoveGrant(Grant g) -> {
                onTable(by, schema, g.table(), "revoke on");
                if (!state.grants().contains(g)) {
                    return new Planned(null, guards);
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.GRANT, SecurityCatalog.grantKey(g)));
            }
            case SecurityChange.CreatePolicy(Policy p) -> {
                Catalog.Table t = onTable(by, schema, p.table(), "create a policy on");
                if (state.policies(p.table()).stream().anyMatch(x -> x.name().equals(p.name()))) {
                    throw new EngineException("policy " + p.table() + "." + p.name() + " exists");
                }
                for (String r : p.roles()) {
                    userRole(r);
                    existing(state, r);
                }
                typed(p, t.def(), state);
                guards.add(new CommitRequest.KeyRead(SystemObjects.TABLE, t.catalogKey()));
                writes.add(new CommitRecord.Write(SystemObjects.POLICY, SecurityCatalog.policyKey(p.table(), p.name()),
                        SecurityCatalog.encodePolicy(p)));
            }
            case SecurityChange.DropPolicy(String table, String name) -> {
                onTable(by, schema, table, "drop a policy on");
                if (state.policies(table).stream().noneMatch(x -> x.name().equals(name))) {
                    throw new EngineException("no policy " + table + "." + name);
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.POLICY, SecurityCatalog.policyKey(table, name)));
            }
            case SecurityChange.SetRowSecurity(String table, boolean on) -> {
                Catalog.Table t = onTable(by, schema, table, "change row security on");
                if (t.rowSecurity() == on) {
                    return new Planned(null, guards);
                }
                writes.add(new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(),
                        Catalog.encode(t.withRowSecurity(on))));
            }
            case SecurityChange.SetPassword(String role, ScramVerifier v) -> {
                self(by, role, "set the password of " + role);
                existing(state, role);
                if (v.iterations() == 0) {
                    throw new EngineException("a password's verifier has a salt and a count");
                }
                writes.add(new CommitRecord.Write(SystemObjects.CREDENTIAL, CredentialCatalog.passwordKey(role),
                        CredentialCatalog.encodePassword(v)));
            }
            case SecurityChange.ClearPassword(String role) -> {
                self(by, role, "clear the password of " + role);
                existing(state, role);
                if (!credentials.hasPassword(role)) {
                    return new Planned(null, guards);
                }
                writes.add(CommitRecord.Write.delete(SystemObjects.CREDENTIAL, CredentialCatalog.passwordKey(role)));
            }
            case SecurityChange.CreateToken(String id, String role, long life, ScramVerifier v) -> {
                self(by, role, "make a token for " + role);
                existing(state, role);
                if (credentials.tokens().stream().anyMatch(t -> t.info().id().equals(id))) {
                    throw new EngineException("token " + id + " exists");
                }
                long expires = life == 0 ? 0 : Math.addExact(nowMicros, life);
                guards.add(new CommitRequest.KeyRead(SystemObjects.CREDENTIAL, CredentialCatalog.tokenKey(id)));
                writes.add(new CommitRecord.Write(SystemObjects.CREDENTIAL, CredentialCatalog.tokenKey(id),
                        CredentialCatalog.encodeToken(new TokenInfo(id, role, nowMicros, expires), v)));
            }
            case SecurityChange.RevokeToken(String id) -> {
                CredentialCatalog.Token t = credentials.tokens().stream().filter(x -> x.info().id().equals(id))
                        .findFirst().orElse(null);
                if (t == null) {
                    return new Planned(null, guards);
                }
                self(by, t.info().role(), "revoke a token of " + t.info().role());
                writes.add(CommitRecord.Write.delete(SystemObjects.CREDENTIAL, CredentialCatalog.tokenKey(id)));
            }
        }
        return new Planned(writes, guards);
    }

    /**
     * What dropping {@code table} also deletes: its grants and policies, so a table later created with its name starts
     * with none. Guards their ranges, so a grant or policy given meanwhile conflicts with the drop.
     */
    static void dropTable(String table, SecurityCatalog.State state, List<CommitRecord.Write> writes,
                          List<CommitRequest.ReadItem> guards) {
        byte[][] grants = SecurityCatalog.grantsOn(table);
        guards.add(new CommitRequest.RangeRead(SystemObjects.GRANT, grants[0], grants[1]));
        byte[][] policies = SecurityCatalog.policiesOn(table);
        guards.add(new CommitRequest.RangeRead(SystemObjects.POLICY, policies[0], policies[1]));
        for (Grant g : state.grants()) {
            if (g.table().equals(table)) {
                writes.add(CommitRecord.Write.delete(SystemObjects.GRANT, SecurityCatalog.grantKey(g)));
            }
        }
        for (Policy p : state.policies(table)) {
            writes.add(CommitRecord.Write.delete(SystemObjects.POLICY, SecurityCatalog.policyKey(table, p.name())));
        }
    }

    /**
     * Checks a policy's predicates type as {@code bool} over a row of {@code def}, the session's role
     * ({@code $session.role}, text) and its roles ({@code $role.<name>}, bool, for a role that exists).
     */
    static void typed(Policy p, TableDef def, SecurityCatalog.State state) {
        Scope scope = policyScope(def, state);
        String what = "policy " + p.table() + "." + p.name();
        for (String predicate : new String[] {p.using(), p.check()}) {
            if (predicate != null) {
                try {
                    Compiler.predicate(SecurityCatalog.parse(predicate, what), scope);
                } catch (ExprException | IllegalArgumentException e) {
                    throw new EngineException(what + ": " + e.getMessage(), e);
                }
            }
        }
    }

    /**
     * What a policy on a table of {@code def} may name: the row's columns, bare; {@code $session.role}, text; and
     * {@code $role.<name>} for a role that exists, bool.
     */
    static Scope policyScope(TableDef def, SecurityCatalog.State state) {
        Scope row = Registration.scope(def);
        return (source, column) -> {
            if (source.equals(SESSION)) {
                if (column.equals("role")) {
                    return ColumnType.TEXT;
                }
                throw new ExprException("the session has role, not " + column);
            }
            if (source.equals(ROLE)) {
                if (!state.exists(column)) {
                    throw new ExprException("no role " + column);
                }
                return ColumnType.BOOL;
            }
            return row.typeOf(source, column);
        };
    }

    /** The source a policy reads the session from. */
    static final String SESSION = dev.vexelray.knowledge.api.query.Expr.Col.SESSION;
    /** The source a policy reads the session's roles from. */
    static final String ROLE = dev.vexelray.knowledge.api.query.Expr.Col.ROLE;

    private static void admin(Access by, String what) {
        if (!by.admin()) {
            throw new EngineException(by.role() + " may not " + what + ": it needs ADMIN");
        }
    }

    /** {@code role} itself, or one with {@code ADMIN}: who may change a role's credentials. */
    private static void self(Access by, String role, String what) {
        userRole(role);
        if (!by.role().equals(role)) {
            admin(by, what);
        }
    }

    private static void userRole(String name) {
        if (Role.isSystem(name)) {
            throw new EngineException("role " + name + " is the engine's");
        }
    }

    private static Role existing(SecurityCatalog.State state, String name) {
        Role r = state.roles().get(name);
        if (r == null) {
            throw new EngineException("no role " + name);
        }
        return r;
    }

    /** The user table {@code name}, which {@code by} must own: refused as absent if it may not see it (A-20). */
    private static Catalog.Table onTable(Access by, Catalog.Schema schema, String name, String what) {
        Catalog.Table t = schema.byName().get(name);
        if (t == null || t.def().isSystem() || !by.sees(name)) {
            throw new EngineException("no table " + name);
        }
        if (!by.owns(name)) {
            throw new EngineException(by.role() + " may not " + what + " " + name + ": it needs ADMIN or ownership");
        }
        return t;
    }

    /**
     * {@code state} with {@code role} put, {@code dropped} gone with its memberships, and the membership
     * {@code removed} (member, role) ended: what a change leaves, for {@link #lastAdmin}.
     */
    private static SecurityCatalog.State with(SecurityCatalog.State state, Role role, String dropped,
                                              String[] removed) {
        Map<String, Role> roles = new HashMap<>(state.roles());
        Map<String, Set<String>> memberOf = new HashMap<>();
        state.memberOf().forEach((k, v) -> memberOf.put(k, new HashSet<>(v)));
        if (role != null) {
            roles.put(role.name(), role);
        }
        if (dropped != null) {
            roles.remove(dropped);
            memberOf.remove(dropped);
            memberOf.values().forEach(v -> v.remove(dropped));
        }
        if (removed != null && memberOf.containsKey(removed[0])) {
            memberOf.get(removed[0]).remove(removed[1]);
        }
        return new SecurityCatalog.State(roles, memberOf, state.grants(), state.policies());
    }

    /** Refuses a change that leaves no role able to log in with {@code ADMIN}, where one could before. */
    private static void lastAdmin(SecurityCatalog.State before, SecurityCatalog.State after) {
        if (admins(before) > 0 && admins(after) == 0) {
            throw new EngineException("this would leave no role that may log in with ADMIN");
        }
    }

    /** How many roles may log in, are not locked, and hold {@code ADMIN} themselves or by membership. */
    static int admins(SecurityCatalog.State state) {
        int n = 0;
        for (Role r : state.roles().values()) {
            if (r.login() && !r.locked()) {
                for (String x : Access.closure(r.name(), state)) {
                    Role def = state.roles().get(x);
                    if (def != null && def.privileges().contains(Privilege.ADMIN)) {
                        n++;
                        break;
                    }
                }
            }
        }
        return n;
    }
}
