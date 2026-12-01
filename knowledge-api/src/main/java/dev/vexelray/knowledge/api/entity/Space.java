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
}
