package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.EmbeddingDef;

/**
 * An embedding space declared with {@link Embedding @Embedding}, as its generated metamodel holds it
 * ({@code DocV1_.TYPE}), for {@code Engine.register} through the package's {@link Schema}.
 */
public interface SpaceType {

    /** The space's definition, in its declared state. */
    EmbeddingDef embedding();
}
