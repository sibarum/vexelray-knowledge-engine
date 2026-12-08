package dev.vexelray.knowledge.runtime;

/**
 * What one client session may hold at once (slice 5 plan C-12): every session is untrusted until M6, which makes these
 * limits per role.
 *
 * @param streamInflight micro-commits sent without an outcome yet, {@code knowledge.stream.inflight}; one past it is
 *                       refused, since the daemon that hears it does not wait
 */
public record SessionLimits(int streamInflight) {

    public SessionLimits {
        if (streamInflight < 1) {
            throw new IllegalArgumentException("knowledge.stream.inflight is at least 1, not " + streamInflight);
        }
    }
}
