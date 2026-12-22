package dev.vexelray.knowledge.api.security;

import dev.vexelray.knowledge.api.Timestamp;

/**
 * An open priority transaction, as {@link Security#priorities()} shows it (architecture.md §7.3).
 *
 * @param id       what {@link Security#endPriority} ends it by
 * @param role     the role it acts as
 * @param begun    when it began
 * @param snapshot the snapshot it reads at, from which old versions are kept for it; {@code null} while it is still
 *                 beginning
 * @param rows     how many rows it has claimed; a table or subtree counts the rows it held at the snapshot
 * @param bytes    how much it has written so far, about as its commit's log record will hold
 */
public record PriorityInfo(long id, String role, Timestamp begun, Timestamp snapshot, long rows, long bytes) {
}
