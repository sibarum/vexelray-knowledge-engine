package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks the component holding an entity's own ID, of type {@code Ref<Self>} and never null (slice 2 plan §4). It is
 * the row's identity, not a column. {@code Txn.newRef} allocates one before the entity is written.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Id {
}
