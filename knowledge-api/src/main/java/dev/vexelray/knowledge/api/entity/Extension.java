package dev.vexelray.knowledge.api.entity;

/**
 * Implemented by a record that is an extension of entity type {@code B} (architecture.md §3.2, slice 2 plan §7.6):
 * data an entity of type {@code B} may gain by promotion and lose by demotion, stored in a table of its own keyed by
 * the entity. Declaring it this way is what makes promoting a {@code B} to an undeclared extension fail to compile.
 * The processor compiles it like an entity, without an {@link Id @Id}, into a metamodel holding an
 * {@link ExtensionType}.
 *
 * @param <B> the base entity type
 */
public interface Extension<B> {
}
