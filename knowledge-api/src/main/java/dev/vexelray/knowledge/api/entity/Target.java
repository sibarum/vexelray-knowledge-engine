package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Marks the {@link Ref} component of an {@link Edge @Edge} record naming the edge's target: a reference, never null,
 * {@code RESTRICT} on delete unless {@link OnDelete} says otherwise. The target may be another edge entity.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@java.lang.annotation.Target(ElementType.RECORD_COMPONENT)
public @interface Target {
}
