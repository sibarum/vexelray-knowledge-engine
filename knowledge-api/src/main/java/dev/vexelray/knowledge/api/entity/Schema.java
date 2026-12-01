package dev.vexelray.knowledge.api.entity;

import java.util.List;

/**
 * The entity types and graphs an application registers with {@code Engine.register} (slice 2 plan §7.3). The processor
 * generates one per package that has entities, named after the package's last segment ({@code ShopSchema} for
 * {@code com.example.shop}), with an {@code INSTANCE}. Registration is explicit: the engine never looks for schemas.
 */
@FunctionalInterface
public interface Schema {

    /** The types, in no particular order. */
    List<EntityType<?>> types();

    /** The extension types, in no particular order. */
    default List<ExtensionType<?, ?>> extensions() {
        return List.of();
    }

    /** The graphs declared with {@link Graph @Graph}, in no particular order (slice 3 plan §7.2). */
    default List<GraphType> graphs() {
        return List.of();
    }

    /** The embedding spaces declared with {@link Embedding @Embedding}, in no particular order (slice 4 plan §7.1). */
    default List<SpaceType> embeddings() {
        return List.of();
    }
}
