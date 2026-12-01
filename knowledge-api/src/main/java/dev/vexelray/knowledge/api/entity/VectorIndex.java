package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.vector.ScoreMode;

import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * A vector index of an {@link Embedding @Embedding} space, of any kind a plugin provides (architecture.md §10, §17
 * Q25), for one metric. {@link Hnsw @Hnsw} is the shorthand for the built-in kind. The plugin, registered with the
 * shard, checks the parameters when the space is registered.
 *
 * <pre>{@code
 * @Embedding(key = "doc@v1", of = Chunk.class, type = ElementType.FLOAT32, dims = 384,
 *            vectorIndexes = @VectorIndex(kind = "mediant", metric = ScoreMode.COSINE, params = "depth=24"))
 * }</pre>
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@java.lang.annotation.Target({})
public @interface VectorIndex {

    /** The plugin's kind. */
    String kind();

    /** The scoring mode it is built for. */
    ScoreMode metric();

    /** Its parameters, each {@code name=value}. */
    String[] params() default {};
}
