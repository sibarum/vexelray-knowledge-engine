package dev.vexelray.knowledge.api.security;

import dev.vexelray.knowledge.api.Outcome;

import java.util.List;
import java.util.Optional;

/**
 * Roles, grants and row policies (architecture.md §12, M6 plan §6.6): changed by {@link #change}, each in a
 * transaction of its own, and read as they are now. In process every change is made as {@link Role#OWNER}; over a
 * link, as the session's role.
 *
 * <pre>{@code
 * Security s = engine.security();
 * s.change(new SecurityChange.CreateRole(Role.user("ada")));
 * s.change(new SecurityChange.AddGrant(Grant.on("ada", Action.SELECT, "person")));
 * s.change(new SecurityChange.CreatePolicy(Policy.of("person", "own", Action.SELECT, "(= owner (col $session role))", null)));
 * s.change(new SecurityChange.SetRowSecurity("person", true));
 * }</pre>
 */
public interface Security {

    /**
     * Makes a change.
     *
     * @return how it ended; it can conflict with a concurrent change
     * @throws dev.vexelray.knowledge.api.EngineException if it is invalid or not allowed: a role or table that does
     *         not exist, a cycle of memberships, a predicate that does not type, a change its maker may not make
     */
    Outcome change(SecurityChange change);

    /** The role named {@code name} now; {@link Role#OWNER} is always there. */
    Optional<Role> role(String name);

    /** Every role now, by name, without {@link Role#OWNER}. */
    List<Role> roles();

    /** The roles {@code role} is directly a member of, by name. */
    List<String> memberOf(String role);

    /** The grants to {@code role} directly, in table, column and action order. */
    List<Grant> grants(String role);

    /** The row policies on {@code table}, by name. */
    List<Policy> policies(String table);

    /** Whether {@code table}'s row security is on. */
    boolean rowSecurity(String table);

    /** The role that owns {@code table}, if it exists. */
    Optional<String> owner(String table);

    /**
     * Sets {@code role}'s password: its verifier is made here, with a new salt and the engine's iteration count, and
     * stored by {@link SecurityChange.SetPassword}. The password is wiped. Over a link, it is made by the client, so
     * the password never crosses it.
     *
     * @throws dev.vexelray.knowledge.api.EngineException as {@link #change} does
     */
    Outcome setPassword(String role, char[] password);

    /**
     * Makes a token that logs in as {@code role}, and answers its text, {@code kvt_<id>_<secret>}, which is shown
     * this once: the engine keeps only its verifier. Made where this is called, so over a link the secret never
     * crosses it.
     *
     * @param lifeMicros how long it logs in for, in microseconds; 0 for no end
     * @throws dev.vexelray.knowledge.api.EngineException as {@link #change} does, or if the change conflicts
     */
    String createToken(String role, long lifeMicros);

    /** The tokens that log in as {@code role}, by id: the role's own, or every role's with {@code ADMIN}. */
    List<TokenInfo> tokens(String role);

    /**
     * The security audit's records from {@code from} up to but not including {@code to}, oldest first (A-14): what
     * is kept, {@code knowledge.audit.retention} long. Reading it is itself a use of {@code AUDIT_READ}.
     *
     * @throws AccessDenied if the role holds no {@link Privilege#AUDIT_READ}
     */
    List<SecurityEvent> audit(dev.vexelray.knowledge.api.Timestamp from, dev.vexelray.knowledge.api.Timestamp to);

    /**
     * The open priority transactions, the first to begin first (architecture.md §7.3): who holds claims, since when, and
     * the snapshot old versions are kept from.
     *
     * @throws AccessDenied if the role holds no {@link Privilege#ADMIN}
     */
    List<PriorityInfo> priorities();

    /**
     * Ends the open priority transaction {@code id}: its claims are released, nothing it wrote is kept, and its next
     * call throws.
     *
     * @return whether this ended it; not if there is none, or it is already committing
     * @throws AccessDenied if the role holds no {@link Privilege#ADMIN}
     */
    boolean endPriority(long id);
}
