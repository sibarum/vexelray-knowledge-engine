package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Privilege;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrCodec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.storage.store.Changes;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Roles, memberships, grants and row policies as rows (M6 plan §6.1, A-3), read at a snapshot as the schema is. Each
 * is a system object: {@code $role}, {@code $member}, {@code $grant} and {@code $policy}. A change is an ordinary
 * commit of writes to their rows, so it is durable through the log, and the state at snapshot S is read like any data
 * at S.
 *
 * <p>Every row begins with its format, 1 for each. Grants and policies are keyed by table first, so dropping a table
 * finds its grants and policies by one range.
 */
public final class SecurityCatalog {

    /** The security objects, in the order {@link #at} reads them. */
    static final int[] OBJECTS = {SystemObjects.ROLE, SystemObjects.MEMBER, SystemObjects.GRANT, SystemObjects.POLICY};

    private static final int ROLE_FORMAT = 1;
    private static final int MEMBER_FORMAT = 1;
    private static final int GRANT_FORMAT = 1;
    private static final int POLICY_FORMAT = 1;

    /**
     * Roles, memberships, grants and policies at one moment. Built-in {@link Role#OWNER} is not among the roles: it
     * has no row.
     *
     * @param roles    by name
     * @param memberOf each member's roles, by member: only members with at least one
     * @param grants   in table, role, column and action order
     * @param policies each table's policies, by name
     */
    public record State(Map<String, Role> roles, Map<String, Set<String>> memberOf, List<Grant> grants,
                        Map<String, List<Policy>> policies) {

        public State {
            roles = Map.copyOf(roles);
            Map<String, Set<String>> m = new HashMap<>();
            memberOf.forEach((k, v) -> m.put(k, Set.copyOf(v)));
            memberOf = Map.copyOf(m);
            grants = List.copyOf(grants);
            Map<String, List<Policy>> p = new HashMap<>();
            policies.forEach((k, v) -> p.put(k, List.copyOf(v)));
            policies = Map.copyOf(p);
        }

        static final State EMPTY = new State(Map.of(), Map.of(), List.of(), Map.of());

        /** Whether a role named {@code name} exists, built-in or not. */
        public boolean exists(String name) {
            return name.equals(Role.OWNER) || roles.containsKey(name);
        }

        /** The roles {@code member} is directly a member of. */
        public Set<String> memberOf(String member) {
            return memberOf.getOrDefault(member, Set.of());
        }

        /** The policies on {@code table}. */
        public List<Policy> policies(String table) {
            return policies.getOrDefault(table, List.of());
        }
    }

    private final VersionStore store;
    /** When roles, memberships, grants or policies changed, as {@link Catalog} keeps for the schema. */
    private final Changes changes;
    /** Decoded states by the change that made them, the latest used last. */
    private final Map<Timestamp, State> byChange = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Timestamp, State> e) {
            return size() > 16;
        }
    };

    SecurityCatalog(VersionStore store) throws IOException {
        this.store = store;
        this.changes = store.follow(OBJECTS);
    }

    /** Decoded states by version: the commit timestamp of each visible row of each object, in key order. */
    private final Map<List<List<Timestamp>>, State> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<List<Timestamp>>, State> e) {
            return size() > 16;
        }
    };

    /** The state at {@code at}. The caller has been served each of {@link #OBJECTS} at {@code at}. */
    public State at(Timestamp at) throws IOException {
        Timestamp change = changes.asOf(at);
        if (change == null) {
            return read(at);
        }
        synchronized (byChange) {
            State known = byChange.get(change);
            if (known != null) {
                return known;
            }
        }
        State s = read(change);                     // the same rows as at `at`: see Catalog
        synchronized (byChange) {
            byChange.put(change, s);
        }
        return s;
    }

    private State read(Timestamp at) throws IOException {
        List<List<byte[]>> rows = new ArrayList<>();
        List<List<Timestamp>> version = new ArrayList<>();
        for (int object : OBJECTS) {
            List<byte[]> r = new ArrayList<>();
            List<Timestamp> v = new ArrayList<>();
            try (VersionStore.Cursor c = store.scan(object, new byte[0], null, at)) {
                while (c.next()) {
                    r.add(c.value());
                    v.add(c.ts());
                }
            }
            rows.add(r);
            version.add(v);
        }
        if (version.stream().allMatch(List::isEmpty)) {
            return State.EMPTY;
        }
        synchronized (cache) {
            State cached = cache.get(version);
            if (cached != null) {
                return cached;
            }
        }
        Map<String, Role> roles = new HashMap<>();
        for (byte[] row : rows.get(0)) {
            Role r = decodeRole(row);
            roles.put(r.name(), r);
        }
        Map<String, Set<String>> memberOf = new HashMap<>();
        for (byte[] row : rows.get(1)) {
            String[] m = decodeMember(row);
            memberOf.computeIfAbsent(m[0], k -> new TreeSet<>()).add(m[1]);
        }
        List<Grant> grants = new ArrayList<>();
        for (byte[] row : rows.get(2)) {
            grants.add(decodeGrant(row));
        }
        Map<String, List<Policy>> policies = new TreeMap<>();
        for (byte[] row : rows.get(3)) {
            Policy p = decodePolicy(row);
            policies.computeIfAbsent(p.table(), k -> new ArrayList<>()).add(p);
        }
        State s = new State(roles, memberOf, grants, policies);
        synchronized (cache) {
            cache.put(version, s);
        }
        return s;
    }

    // ---- keys ----

    static byte[] roleKey(String name) {
        return Keys.encode(List.of(ColumnType.TEXT), List.of(name));
    }

    static byte[] memberKey(String member, String role) {
        return Keys.encode(List.of(ColumnType.TEXT, ColumnType.TEXT), List.of(member, role));
    }

    /** A grant's key: table, role, column ({@code ""} for the whole table) and action. */
    static byte[] grantKey(Grant g) {
        return Keys.encode(List.of(ColumnType.TEXT, ColumnType.TEXT, ColumnType.TEXT, ColumnType.TEXT),
                List.of(g.table(), g.role(), g.column() == null ? "" : g.column(), g.action().name()));
    }

    /** The range of every grant on {@code table}: {@code [from, to)}. */
    static byte[][] grantsOn(String table) {
        return tableRange(table);
    }

    static byte[] policyKey(String table, String name) {
        return Keys.encode(List.of(ColumnType.TEXT, ColumnType.TEXT), List.of(table, name));
    }

    /** The range of every policy on {@code table}: {@code [from, to)}. */
    static byte[][] policiesOn(String table) {
        return tableRange(table);
    }

    /**
     * The keys whose first component is {@code table}: from its one-component key, which sorts before any longer key
     * with that prefix, to the one-component key of the next text, {@code table + "\0"}, which sorts after all of
     * them.
     */
    private static byte[][] tableRange(String table) {
        return new byte[][] {Keys.encode(List.of(ColumnType.TEXT), List.of(table)),
                Keys.encode(List.of(ColumnType.TEXT), List.of(table + "\0"))};
    }

    // ---- rows ----

    /** A role's row, format 1: its name, login, locked, its privileges by name, and its two limits. */
    static byte[] encodeRole(Role r) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, ROLE_FORMAT);
        text(out, r.name());
        out.writeByte(r.login() ? 1 : 0);
        out.writeByte(r.locked() ? 1 : 0);
        List<Privilege> privileges = r.privileges().stream().sorted().toList();
        Varint.write(out, privileges.size());
        privileges.forEach(p -> text(out, p.name()));
        Varint.write(out, r.streamInflight());
        Varint.write(out, r.sessionsMax());
        return out.toByteArray();
    }

    static Role decodeRole(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = format(row, ROLE_FORMAT, "$role");
            String name = text(in);
            boolean login = in.readByte() == 1;
            boolean locked = in.readByte() == 1;
            Set<Privilege> privileges = EnumSet.noneOf(Privilege.class);
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                privileges.add(Privilege.valueOf(text(in)));
            }
            int streamInflight = Varint.readLength(in, Integer.MAX_VALUE);
            int sessionsMax = Varint.readLength(in, Integer.MAX_VALUE);
            end(in, "$role");
            return new Role(name, login, locked, privileges, streamInflight, sessionsMax);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $role row: " + e.getMessage());
        }
    }

    /** A membership's row, format 1: the member and the role. */
    static byte[] encodeMember(String member, String role) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, MEMBER_FORMAT);
        text(out, member);
        text(out, role);
        return out.toByteArray();
    }

    static String[] decodeMember(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = format(row, MEMBER_FORMAT, "$member");
            String[] m = {text(in), text(in)};
            end(in, "$member");
            return m;
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $member row: " + e.getMessage());
        }
    }

    /** A grant's row, format 1: the role, table, column ({@code ""} for none), action, and the role that gave it. */
    static byte[] encodeGrant(Grant g, String grantor) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, GRANT_FORMAT);
        text(out, g.role());
        text(out, g.table());
        text(out, g.column() == null ? "" : g.column());
        text(out, g.action().name());
        text(out, grantor);
        return out.toByteArray();
    }

    static Grant decodeGrant(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = format(row, GRANT_FORMAT, "$grant");
            String role = text(in);
            String table = text(in);
            String column = text(in);
            Action action = Action.valueOf(text(in));
            text(in);
            end(in, "$grant");
            return new Grant(role, table, column.isEmpty() ? null : column, action);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $grant row: " + e.getMessage());
        }
    }

    /**
     * A policy's row, format 1: its table, name and action; {@code using} and {@code check} each as a presence byte
     * and IR bytes; and its roles, sorted.
     *
     * @throws IllegalArgumentException if a predicate does not parse
     */
    static byte[] encodePolicy(Policy p) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, POLICY_FORMAT);
        text(out, p.table());
        text(out, p.name());
        text(out, p.action().name());
        predicate(out, p.using());
        predicate(out, p.check());
        List<String> roles = p.roles().stream().sorted().toList();
        Varint.write(out, roles.size());
        roles.forEach(r -> text(out, r));
        return out.toByteArray();
    }

    static Policy decodePolicy(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = format(row, POLICY_FORMAT, "$policy");
            String table = text(in);
            String name = text(in);
            Action action = Action.valueOf(text(in));
            String using = predicate(in);
            String check = predicate(in);
            Set<String> roles = new TreeSet<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                roles.add(text(in));
            }
            end(in, "$policy");
            return new Policy(table, name, action, using, check, roles);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $policy row: " + e.getMessage());
        }
    }

    /** A policy's predicate, parsed from its text form. */
    static Expr parse(String predicate, String what) {
        try {
            return IrText.parseExpr(predicate);
        } catch (ExprException e) {
            throw new IllegalArgumentException(what + ": " + e.getMessage(), e);
        }
    }

    /** A policy with its predicates in canonical text form, as the catalog gives it back. */
    static Policy canonical(Policy p) {
        String what = "policy " + p.table() + "." + p.name();
        return new Policy(p.table(), p.name(), p.action(),
                p.using() == null ? null : IrText.print(parse(p.using(), what)),
                p.check() == null ? null : IrText.print(parse(p.check(), what)), p.roles());
    }

    private static void predicate(ByteWriter out, String predicate) {
        if (predicate == null) {
            out.writeByte(0);
            return;
        }
        out.writeByte(1);
        byte[] ir = IrCodec.encode(parse(predicate, "a policy's predicate"));
        Varint.write(out, ir.length);
        out.writeBytes(ir);
    }

    private static String predicate(ByteReader in) {
        if (in.readByte() == 0) {
            return null;
        }
        return IrText.print(IrCodec.decodeExpr(in.readBytes(Varint.readLength(in, in.remaining()))));
    }

    private static ByteReader format(byte[] row, int expected, String object) throws StoreCorruptedException {
        ByteReader in = new ByteReader(row);
        long format = Varint.read(in);
        if (format != expected) {
            throw new StoreCorruptedException("a " + object + " row has format " + format);
        }
        return in;
    }

    private static void end(ByteReader in, String object) throws StoreCorruptedException {
        if (in.hasRemaining()) {
            throw new StoreCorruptedException("bytes after a " + object + " row");
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }

    /** Grants in table, role, column and action order: their keys' order. */
    static final Comparator<Grant> ORDER = Comparator.comparing(Grant::table).thenComparing(Grant::role)
            .thenComparing(g -> g.column() == null ? "" : g.column()).thenComparing(g -> g.action().name());
}
