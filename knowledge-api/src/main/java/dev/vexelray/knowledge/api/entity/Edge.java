package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a record as an edge entity type (slice 3 plan §7.1). It replaces {@link Entity @Entity} and implies it: the
 * record is an entity, with its own {@link Id @Id}, properties, indexes, checks and extensions, compiled the same way,
 * and its table also names exactly one {@link Source @Source} and one {@link Target @Target} component, references to
 * entity types (edge types among them, since an edge is a node too), never {@link Nullable @Nullable}. A source that
 * is also the {@link Parent @Parent} co-locates the edge with it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Edge {

    /** The table's name; by default the record's simple name in snake case, as for {@link Entity#table()}. */
    String table() default "";
}
