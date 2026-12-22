package dev.vexelray.knowledge.api.security;

import java.util.Objects;
import java.util.Set;

/**
 * A row policy (M6 plan A-6): which rows of {@code table} a role sees or may write, once the table's row security is
 * on. Predicates are in the plan IR's text form, over the row's columns; the session's role,
 * {@code (col $session role)}, text; and whether the session is a role, by membership or as itself,
 * {@code (col $role <name>)}, bool. The IR has no functions, so these are columns of two reserved sources.
 *
 * <ul>
 *   <li>{@link Action#SELECT} and {@link Action#DELETE}: {@code using}, on the row before; no {@code check}.</li>
 *   <li>{@link Action#INSERT}: {@code check}, on the row after; no {@code using}.</li>
 *   <li>{@link Action#UPDATE}: {@code using} on the row before, and {@code check} on the row after, which is
 *       {@code using} again if not given.</li>
 * </ul>
 *
 * Several policies on one action are OR'd. A table with row security on and no policy for an action shows no rows to
 * it. {@code ADMIN} and the table's owner bypass policies.
 *
 * @param table  the table
 * @param name   its name, unique on the table
 * @param action the action it applies to
 * @param using  the predicate on the row before, or {@code null}
 * @param check  the predicate on the row after, or {@code null}
 * @param roles  the roles it applies to, and to their members; empty for every role
 */
public record Policy(String table, String name, Action action, String using, String check, Set<String> roles) {

    public Policy {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(action, "action");
        roles = Set.copyOf(roles);
        String what = "policy " + table + "." + name + " on " + action;
        switch (action) {
            case SELECT, DELETE -> {
                if (using == null || check != null) {
                    throw new IllegalArgumentException(what + " has a USING predicate and no CHECK");
                }
            }
            case INSERT -> {
                if (using != null || check == null) {
                    throw new IllegalArgumentException(what + " has a CHECK predicate and no USING");
                }
            }
            case EMBED -> throw new IllegalArgumentException(what + ": EMBED has no policies of its own, and reaches the"
                    + " rows SELECT's allow");
            case UPDATE -> {
                if (using == null) {
                    throw new IllegalArgumentException(what + " has a USING predicate");
                }
            }
        }
    }

    /** A policy for every role. */
    public static Policy of(String table, String name, Action action, String using, String check) {
        return new Policy(table, name, action, using, check, Set.of());
    }

    /** This policy for {@code roles} and their members only. */
    public Policy to(String... only) {
        return new Policy(table, name, action, using, check, Set.of(only));
    }

    /** The predicate on the row after: {@code check}, or for an update without one, {@code using}. */
    public String after() {
        return check != null ? check : action == Action.UPDATE ? using : null;
    }
}
