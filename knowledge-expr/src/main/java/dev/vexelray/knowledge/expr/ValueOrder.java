package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Json;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * The value order of each column type ({@link ColumnType}), {@code null} first: the order the key encoding
 * preserves, so a comparison in an expression agrees with an index scan. Equality is this order's: {@code 1.0}
 * equals {@code 1.00}, and {@code -0.0} is below {@code 0.0} as in {@link Double#compare}.
 */
public final class ValueOrder {

    private ValueOrder() {
    }

    /**
     * Compares two values of {@code type}, either of which may be {@code null}.
     *
     * @throws IllegalArgumentException for {@code json}, which has no order
     */
    public static int compare(ColumnType type, Object a, Object b) {
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : -1) : 1;
        }
        if (type.isArray()) {
            List<?> x = (List<?>) a;
            List<?> y = (List<?>) b;
            for (int i = 0; i < Math.min(x.size(), y.size()); i++) {
                int c = compare(type.elementType(), x.get(i), y.get(i));
                if (c != 0) {
                    return c;
                }
            }
            return Integer.compare(x.size(), y.size());
        }
        return switch (type) {
            case BOOL -> Boolean.compare((Boolean) a, (Boolean) b);
            case INT4 -> Integer.compare((Integer) a, (Integer) b);
            case INT8 -> Long.compare((Long) a, (Long) b);
            case FLOAT8 -> Double.compare((Double) a, (Double) b);
            case TEXT -> Json.KEY_ORDER.compare((String) a, (String) b);
            case BYTES -> Arrays.compareUnsigned((byte[]) a, (byte[]) b);
            case UUID -> {
                UUID x = (UUID) a;
                UUID y = (UUID) b;
                int c = Long.compareUnsigned(x.getMostSignificantBits(), y.getMostSignificantBits());
                yield c != 0 ? c : Long.compareUnsigned(x.getLeastSignificantBits(), y.getLeastSignificantBits());
            }
            case TIMESTAMP -> ((Instant) a).compareTo((Instant) b);
            case ID -> ((Id) a).compareTo((Id) b);
            case DECIMAL -> ((BigDecimal) a).compareTo((BigDecimal) b);
            case JSON -> throw new IllegalArgumentException("json has no order");
            default -> throw new IllegalStateException("unreachable: " + type);
        };
    }

    /** Whether two values of {@code type} are equal: by the order, and for {@code json} by value. */
    public static boolean equal(ColumnType type, Object a, Object b) {
        if (type == ColumnType.JSON) {
            return a == null ? b == null : a.equals(b);
        }
        return compare(type, a, b) == 0;
    }
}
