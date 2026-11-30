package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Bounds a {@code BigDecimal} component, as SQL's {@code numeric(precision, scale)} does, except that a value is never
 * rounded: one with more than {@code scale} digits after the point, or more than {@code precision − scale} before it,
 * is refused when the entity is written.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.RECORD_COMPONENT)
public @interface Decimal {

    /** The most significant digits in all. */
    int precision();

    /** The most digits after the point. */
    int scale();
}
