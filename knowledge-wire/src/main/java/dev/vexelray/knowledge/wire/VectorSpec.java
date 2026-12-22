package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A micro-commit's vector for an entity, on the condition that its sources are still those {@code token} stands for:
 * {@code Write.Vector}.
 */
@IntrabufMessage(name = "knowledge.wire.VectorSpec", compat = Compat.FULL)
public record VectorSpec(String space, VecSpec vec, String instruction, long token) {
}
