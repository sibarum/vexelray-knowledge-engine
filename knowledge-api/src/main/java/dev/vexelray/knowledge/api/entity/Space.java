package dev.vexelray.knowledge.api.entity;

/**
 * An embedding space over one entity type {@code T}, as generated metamodels hold it ({@code DocV1_.SPACE}): what typed
 * vector writes and searches name (slice 4 plan §7.8).
 *
 * @param space  the space
 * @param entity the entity type, one the space applies to
 */
public record Space<T>(SpaceType space, EntityType<T> entity) {

    public Space {
        if (!space.embedding().tables().contains(entity.table().name())) {
            throw new IllegalArgumentException("space " + space.embedding().key() + " does not apply to "
                    + entity.table().name());
        }
    }

    /** The space's key. */
    public String key() {
        return space.embedding().key();
    }

    /** The score of the stage's entity's vector in this space against {@code query}, for {@code orderBy} and {@code where}. */
    public Score<T> similarity(dev.vexelray.knowledge.api.vector.ScoreMode mode,
                               dev.vexelray.knowledge.api.vector.Vec query) {
        return new Score<>(new dev.vexelray.knowledge.api.query.Expr.Similarity(mode, key(), entity.table().name(),
                query));
    }
}
