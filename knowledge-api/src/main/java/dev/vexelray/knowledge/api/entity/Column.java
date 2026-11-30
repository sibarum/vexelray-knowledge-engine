package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.ColumnType;

/**
 * A column of an entity type in its generated metamodel ({@code Person_.age}): what the typed query API (slice 2
 * plan §6) names columns by, so a query naming a column that does not exist does not compile.
 *
 * @param table  the table of the entity or extension
 * @param name   the column's name
 * @param column the column's type
 * @param <E>    the entity
 * @param <V>    the component's Java type
 */
public record Column<E, V>(String table, String name, ColumnType column) {
}
