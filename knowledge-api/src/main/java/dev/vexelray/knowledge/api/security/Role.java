package dev.vexelray.knowledge.api.security;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * A role (M6 plan A-2): a user, if it may log in, or a group of grants that roles are members of. A role holds the
 * grants and privileges given to it and to every role it is a member of.
 *
 * @param name          its name, as a column's: ASCII letters, digits and underscores; {@link #OWNER} is the
 *                      engine's
 * @param login         whether a session may log in as it
 * @param locked        whether its sessions are refused, though it keeps its grants
 * @param privileges    the engine privileges given to it directly
 * @param streamInflight the most micro-commits a session of it may have without an outcome; 0 for the engine's
 *                      default ({@code knowledge.stream.inflight}) (A-18)
 * @param sessionsMax   the most sessions it may have open at once; 0 for no limit (A-18)
 */
public record Role(String name, boolean login, boolean locked, Set<Privilege> privileges, int streamInflight,
                   int sessionsMax) {

    /**
     * The built-in owner (A-12): the role of embedded sessions and of the engine in process. It holds
     * {@link Privilege#ADMIN}, exists in every store without a row, cannot log in over a network, and cannot be
     * changed or dropped. Tables created in process, or stored before M6, are its.
     */
    public static final String OWNER = "$owner";

    public Role {
        Objects.requireNonNull(name, "name");
        if (!name.equals(OWNER) && !isName(name)) {
            throw new IllegalArgumentException("bad role name: " + name + "; a role's name is as a column's: an ASCII "
                    + "letter or underscore, then letters, digits and underscores, at most 128 characters");
        }
        privileges = privileges.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(privileges));
        if (streamInflight < 0 || sessionsMax < 0) {
            throw new IllegalArgumentException("role " + name + ": a limit is 0 (the default) or more");
        }
    }

    /** A role that cannot log in, without privileges: a group to grant to. */
    public static Role group(String name) {
        return new Role(name, false, false, Set.of(), 0, 0);
    }

    /** A role that may log in, without privileges. */
    public static Role user(String name) {
        return new Role(name, true, false, Set.of(), 0, 0);
    }

    /** This role with {@code privileges} as well as its own. */
    public Role with(Privilege... more) {
        EnumSet<Privilege> all = privileges.isEmpty() ? EnumSet.noneOf(Privilege.class) : EnumSet.copyOf(privileges);
        all.addAll(Set.of(more));
        return new Role(name, login, locked, all, streamInflight, sessionsMax);
    }

    /** This role locked or unlocked. */
    public Role locked(boolean on) {
        return new Role(name, login, on, privileges, streamInflight, sessionsMax);
    }

    /** This role with its limits. */
    public Role limits(int streamInflight, int sessionsMax) {
        return new Role(name, login, locked, privileges, streamInflight, sessionsMax);
    }

    /**
     * Whether {@code name} is a name as a column's is, so that a policy can name the role as a column of
     * {@code $role}: an ASCII letter or underscore, then ASCII letters, digits and underscores, at most 128 characters.
     */
    static boolean isName(String name) {
        boolean ok = !name.isEmpty() && name.length() <= 128;
        for (int i = 0; ok && i < name.length(); i++) {
            char c = name.charAt(i);
            ok = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || i > 0 && c >= '0' && c <= '9';
        }
        return ok;
    }

    /** Whether {@code name} is the engine's: it begins with {@code $}. */
    public static boolean isSystem(String name) {
        return name.startsWith("$");
    }
}
