package dev.vexelray.knowledge.api.entity;

/**
 * A reference column of an entity type in its generated metamodel ({@code Person_.team}). It names its target by
 * table rather than holding the target's {@link EntityType}, so two metamodel classes referring to each other never
 * wait on each other's initialisation.
 *
 * @param type   the entity type
 * @param name   the column's name
 * @param target the referenced entity type's table
 * @param <E>    the entity
 * @param <T>    the referenced entity
 */
public record RefColumn<E, T>(EntityType<E> type, String name, String target) {
}
