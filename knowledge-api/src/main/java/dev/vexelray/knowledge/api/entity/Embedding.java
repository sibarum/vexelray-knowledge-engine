package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Declares an embedding space, one version of a semantic index, on an interface (slice 4 plan §7.1).
 * {@code knowledge-processor} checks it and generates {@code <Interface>_}, holding the space's {@link SpaceType} as
 * {@code TYPE} and a {@link Space} per entity type it applies to ({@code SPACE}, or {@code SPACE_<TABLE>} when there
 * are several); the package's {@link Schema} lists it.
 *
 * <pre>{@code
 * @Embedding(key = "doc@v1", of = Chunk.class, from = "text", type = ElementType.FLOAT32, dims = 384,
 *            indexes = @Hnsw(metric = ScoreMode.COSINE))
 * interface DocV1 {}
 * }</pre>
 *
 * <p>A new model is a new version: a new interface with a new key, beside the old.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE)
public @interface Embedding {

    /** {@code <base>@<version>}: {@code doc@v1}. */
    String key();

    /** The entity types it applies to: {@link Entity @Entity} or {@link Edge @Edge} records, not extensions. */
    Class<?>[] of();

    /** The components its vectors are computed from, in every type of {@link #of()}; none by default. */
    String[] from() default {};

    /** The element type. */
    ElementType type();

    /** The number of dimensions. */
    int dims();

    /** Whether a commit inserting an entity, or changing a source, must write its vector too. */
    boolean synchronous() default true;

    /** Its HNSW indexes. With {@link #vectorIndexes()}, at most one index per metric. */
    Hnsw[] indexes() default {};

    /** Its indexes of other kinds, from plugins. */
    VectorIndex[] vectorIndexes() default {};

    /** Its entity-resolution threshold; {@code NaN} for none. */
    double threshold() default Double.NaN;

    /** Its state when first registered: {@link EmbeddingState#ACTIVE} or {@link EmbeddingState#BUILDING}. */
    EmbeddingState state() default EmbeddingState.ACTIVE;
}
