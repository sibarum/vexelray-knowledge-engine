package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a record as an entity type (slice 2 plan §7.2): {@code knowledge-processor} compiles it into a codec, a table
 * definition and a metamodel class named after it with a trailing underscore ({@code Person_}), and lists it in its
 * package's generated {@link Schema}. Exactly one component is {@link Id @Id}, of type {@code Ref<Self>}.
 *
 * <p>Components are {@code NOT NULL} unless {@link Nullable @Nullable}. A component may be a scalar
 * ({@code boolean}, {@code int}, {@code long}, {@code double} or their boxes, {@code String}, {@code byte[]},
 * {@code UUID}, {@code Instant}, {@code BigDecimal}, {@code Json}, the engine's {@code Id}), a {@code List} of a
 * scalar, an enum (stored as its constant's name), a {@link Ref} to another entity type (a reference), or a record
 * that is not an entity, embedded as columns named {@code <component>_<field>}.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Entity {

    /** The table's name; by default the record's simple name in snake case ({@code OrderLine} is {@code order_line}). */
    String table() default "";
}
