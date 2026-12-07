package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A row's vector in a space, or null if it has none, with its instruction and whether it is stale.
 */
@IntrabufMessage(name = "knowledge.wire.VectorFound", compat = Compat.FULL)
public record VectorFound(@IdempotencyKey long id, VecSpec vec, String instruction, boolean stale) {

    public static final Topic<VectorFound> TOPIC = Topic.edge(VectorFound.class);
}
