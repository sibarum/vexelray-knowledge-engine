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

    /**
     * Sets a role's password, by its verifier: made by {@link Security#setPassword} where the password is typed, so
     * the password itself never crosses a link. The role's own, or by {@code ADMIN}.
     */
    record SetPassword(String role, ScramVerifier verifier) implements SecurityChange {
    }

    /** Removes a role's password: it then logs in by token alone. The role's own, or by {@code ADMIN}. */
    record ClearPassword(String role) implements SecurityChange {
    }

    /**
     * Stores a token by its verifier, made by {@link Security#createToken} with the secret, which is never stored. It
     * is made when this commits, and logs in for {@code lifeMicros} from then, or with no end for 0. For the role
     * itself, or by {@code ADMIN}.
     */
    record CreateToken(String id, String role, long lifeMicros, ScramVerifier verifier) implements SecurityChange {

        public CreateToken {
            if (!TokenInfo.isId(id) || lifeMicros < 0) {
                throw new IllegalArgumentException("a token has an id of 16 lowercase hex digits, and a life of 0 (no"
                        + " end) or more");
            }
            if (verifier.iterations() != 0) {
                throw new IllegalArgumentException("a token's verifier has no salt and no count");
            }
        }
    }

    /** Revokes a token: by its role, or by {@code ADMIN}. Revoking one that does not exist changes nothing. */
    record RevokeToken(String id) implements SecurityChange {
    }
}
