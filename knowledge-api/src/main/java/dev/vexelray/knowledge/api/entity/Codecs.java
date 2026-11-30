package dev.vexelray.knowledge.api.entity;

import java.math.BigDecimal;
import java.util.List;

/** Helpers for the code {@code knowledge-processor} generates. Not for applications. */
public final class Codecs {

    private Codecs() {
    }

    /**
     * {@code value}, which must not be null: an embedded record's value, whose fields are columns.
     *
     * @throws IllegalArgumentException if it is null
     */
    public static <T> T present(T value, String component) {
        if (value == null) {
            throw new IllegalArgumentException(component + " is null, and is not @Nullable");
        }
        return value;
    }

    /**
     * {@code value} if it fits {@code @Decimal(precision, scale)}, or null.
     *
     * @throws IllegalArgumentException if it has more than {@code scale} digits after the point or more than
     *                                  {@code precision − scale} before it
     */
    public static BigDecimal decimal(BigDecimal value, int precision, int scale, String column) {
        if (value == null) {
            return null;
        }
        BigDecimal v = value.stripTrailingZeros();
        int after = Math.max(v.scale(), 0);
        int before = Math.max(v.precision() - v.scale(), 0);
        if (after > scale || before > precision - scale) {
            throw new IllegalArgumentException(column + " = " + value + " does not fit decimal(" + precision + ", "
                    + scale + ")");
        }
        return value;
    }

    /** The ID a reference holds, or null. */
    public static dev.vexelray.knowledge.api.Id id(Ref<?> ref) {
        return ref == null ? null : ref.id();
    }

    /** The reference holding the ID in a column, or null. */
    public static <T> Ref<T> ref(Object id) {
        return id == null ? null : Ref.of((dev.vexelray.knowledge.api.Id) id);
    }

    /** The list in an array column, typed. */
    @SuppressWarnings("unchecked")
    public static <T> List<T> list(Object value) {
        return (List<T>) value;
    }

    /** The enum constant named in a column, or null. */
    public static <E extends Enum<E>> E constant(Object name, E[] constants) {
        if (name == null) {
            return null;
        }
        for (E e : constants) {
            if (e.name().equals(name)) {
                return e;
            }
        }
        throw new IllegalArgumentException("no constant named " + name);
    }

    /** The name of an enum constant, or null. */
    public static String name(Enum<?> constant) {
        return constant == null ? null : constant.name();
    }
}
