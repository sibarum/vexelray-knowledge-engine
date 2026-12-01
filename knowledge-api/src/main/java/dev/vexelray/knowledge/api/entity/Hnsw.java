package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.vector.ScoreMode;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/** An HNSW index of an {@link Embedding @Embedding} space, for one metric (slice 4 plan §4). */
@Documented
@Retention(RetentionPolicy.CLASS)
@java.lang.annotation.Target({})
public @interface Hnsw {

    /** The scoring mode it is built for. */
    ScoreMode metric();

    /** Neighbours per node above layer 0. */
    int m() default EmbeddingDef.Hnsw.DEFAULT_M;

    /** The candidate list while building. */
    int efConstruction() default EmbeddingDef.Hnsw.DEFAULT_EF_CONSTRUCTION;
}
