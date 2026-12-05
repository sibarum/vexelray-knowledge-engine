package dev.vexelray.knowledge.acceptance;

import dev.vexelray.runtime.api.Local;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The workload daemon's own wake: sent once as it starts, and after each of the kill test's batches, so each batch is
 * one delivery, paced by the daemon's frame. A state, so wakes never pile up. Never leaves its runtime.
 */
@IntrabufMessage(name = "acceptance.Go")
public record Go(String part) {

    @Local
    public static final Topic<Go> TOPIC = Topic.state(Go.class);
}
