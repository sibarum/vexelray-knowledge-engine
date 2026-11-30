package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks the {@link Ref} component naming an entity's parent, making its type hierarchical (architecture.md §3.3,
 * slice 2 plan §7.6): the entity's storage key is its parent's followed by its own ID, so a subtree is one range per
 * type. Never null. Like any reference its delete rule is {@code RESTRICT} unless {@link OnDelete} says otherwise;
 * {@code CASCADE} deletes the subtree. Changing it is not a {@code put}: {@code Txn.reparent} moves the subtree.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Parent {
}
