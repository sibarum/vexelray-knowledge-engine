package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A secondary index on an entity's columns, by their column names (an embedded field is {@code <component>_<field>}). */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
@Repeatable(Indexes.class)
public @interface Index {

    /** The index's name, unique in the database. */
    String name();

    /** The indexed columns, most significant first. */
    String[] on();

    /** Whether at most one entity may have each key. */
    boolean unique() default false;
}
