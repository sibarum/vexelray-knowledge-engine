package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks the {@link Ref} component of an {@link Edge @Edge} record naming the edge's source: a reference, never null,
 * {@code RESTRICT} on delete unless {@link OnDelete} says otherwise. With {@link Parent @Parent} too, the edge is
 * co-located with its source.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Source {
}
