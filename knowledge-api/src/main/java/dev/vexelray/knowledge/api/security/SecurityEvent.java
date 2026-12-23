package dev.vexelray.knowledge.api.security;

import dev.vexelray.knowledge.api.Timestamp;

import java.util.Objects;

/**
 * One record of the security audit (M6 plan A-14), stored in {@code $audit} and kept for
 * {@code knowledge.audit.retention}. Read with {@link Security#audit}, which needs {@link Privilege#AUDIT_READ}.
 *
 * @param at     when it happened, on the engine's clock
 * @param role   the role it is about: who logged in or tried to, who made a change, who used a privilege
 * @param peer   the peer's address, or {@code null}: the runtime does not tell it yet (M6 plan G2)
 * @param event  what happened: one of {@link #LOGIN}, {@link #LOGIN_REFUSED}, {@link #CHANGE},
 *               {@link #CHANGE_REFUSED}, {@link #PRIVILEGE}, {@link #PRIORITY_BEGUN}, {@link #PRIORITY_ENDED} or
 *               {@link #LEAD_HANDED_OVER}
 * @param detail what more is known: the mechanism, the change, the refusal or the privilege; never a secret
 */
public record SecurityEvent(Timestamp at, String role, String peer, String event, String detail) {

    /** A session logged in; the detail is its mechanism. */
    public static final String LOGIN = "login";
    /** A login was refused; the role is the one it claimed, and the detail why, as the client was told it. */
    public static final String LOGIN_REFUSED = "login refused";
    /** A change to roles, members, grants, policies or credentials committed; the detail says which. */
    public static final String CHANGE = "change";
    /** A change was refused, the role not allowed it or it not valid; the detail says which, and why. */
    public static final String CHANGE_REFUSED = "change refused";
    /** A session used a privilege: its first use, or each with {@code knowledge.audit.privileges=all}. */
    public static final String PRIVILEGE = "privilege";
    /** A priority transaction began; the detail is its id and what it claimed. Every one is recorded. */
    public static final String PRIORITY_BEGUN = "priority begun";
    /** A priority transaction ended; the detail is its id and how. */
    public static final String PRIORITY_ENDED = "priority ended";
    /** A replica was told to hand its lead over; the detail says from which, in which term, and to which. */
    public static final String LEAD_HANDED_OVER = "lead handed over";

    public SecurityEvent {
        Objects.requireNonNull(at, "at");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(event, "event");
        Objects.requireNonNull(detail, "detail");
    }
}
