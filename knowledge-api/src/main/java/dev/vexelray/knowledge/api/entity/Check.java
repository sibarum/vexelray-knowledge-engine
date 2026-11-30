package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A check constraint on an entity (slice 2 plan §7.5): a boolean expression over its columns in the plan IR's text
 * form, such as {@code (>= age 18)}. The processor parses and types it, so a bad check fails the build.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
@Repeatable(Checks.class)
public @interface Check {

    /** The constraint's name, unique in the entity. */
    String name();

    /** The expression. */
    String expr();
}
