package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** An open priority transaction, as an admin sees it: {@code PriorityInfo}. */
@IntrabufMessage(name = "knowledge.wire.PrioritySpec", compat = Compat.FULL)
public record PrioritySpec(long priority, String role, Stamp begun, Stamp snapshot, long rows, long bytes,
                           boolean away) {
}
