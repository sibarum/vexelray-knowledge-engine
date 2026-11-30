package dev.vexelray.knowledge.api.entity;

/**
 * A reference column of an entity type in its generated metamodel ({@code Person_.team}). It names its target by
 * table rather than by its {@link EntityType}, so two metamodel classes referring to each other never
 * wait on each other's initialisation.
 *
 * @param table  the table of the entity or extension
 * @param name   the column's name
 * @param target the referenced entity type's table
 * @param <E>    the entity
 * @param <T>    the referenced entity
 */
public record RefColumn<E, T>(String table, String name, String target) {
}
