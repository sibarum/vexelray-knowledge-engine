package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.DeleteRule;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** What deleting the entity a {@link Ref} component refers to does to this one; {@code RESTRICT} if absent. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface OnDelete {

    DeleteRule value();
}
