package dev.vexelray.knowledge.api.security;

/**
 * A change to roles, grants or policies (M6 plan §6.1), committed in a transaction of its own as a schema change is.
 * Changes to roles need {@link Privilege#ADMIN}; grants, policies and row security on a table need {@code ADMIN} or
 * the table's ownership.
 */
public sealed interface SecurityChange {

    /** Creates a role. A name beginning with {@code $} is the engine's. */
    record CreateRole(Role role) implements SecurityChange {
    }

    /** Replaces a role's attributes: login, lock, privileges and limits. */
    record AlterRole(Role role) implements SecurityChange {
    }

    /**
     * Drops a role, with its memberships and the grants to it. Refused while it owns a table or a policy names it, and
     * when it would leave no role that may log in with {@code ADMIN}, where one had.
     */
    record DropRole(String role) implements SecurityChange {
    }

    /** Makes {@code member} a member of {@code role}: it inherits its grants and privileges. Refused if a cycle. */
    record AddMember(String member, String role) implements SecurityChange {
    }

    /** Ends {@code member}'s membership of {@code role}, if it has one. */
    record RemoveMember(String member, String role) implements SecurityChange {
    }

    /** Gives a grant. Giving one that exists changes nothing. */
    record AddGrant(Grant grant) implements SecurityChange {
    }

    /** Takes a grant away, if it exists. */
    record RemoveGrant(Grant grant) implements SecurityChange {
    }

    /** Creates a row policy on a table. */
    record CreatePolicy(Policy policy) implements SecurityChange {
    }

    /** Drops a table's row policy. */
    record DropPolicy(String table, String name) implements SecurityChange {
    }

    /** Turns a table's row security on or off. */
    record SetRowSecurity(String table, boolean on) implements SecurityChange {
    }
}
