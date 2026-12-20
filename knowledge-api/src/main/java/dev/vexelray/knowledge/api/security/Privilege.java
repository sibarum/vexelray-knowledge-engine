package dev.vexelray.knowledge.api.security;

/**
 * An engine privilege (architecture.md §12.2, M6 plan A-13), held by a role and inherited by its members.
 */
public enum Privilege {

    /** Everything: roles, grants and policies, every table, and bypassing row security. */
    ADMIN,

    /** Stamping one's own snapshot and proposing commit timestamps (architecture.md §6.2). */
    TRUSTED_CLOCK,

    /** Priority transactions (§7.3). Grantable from M6; a transaction may claim it once slice 6 builds them. */
    COMMIT_PRIORITY,

    /** {@code READ UNCOMMITTED} isolation. Grantable from M6; there is no such isolation yet. */
    READ_UNCOMMITTED,

    /** Reading the security audit (M6 plan A-14). */
    AUDIT_READ
}
