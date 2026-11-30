package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;

import java.math.BigDecimal;

/** Numeric promotion: {@code int4} to {@code int8} to {@code decimal}, and an integer with {@code float8} to it. */
final class Numeric {

    private Numeric() {
    }

    static boolean isNumeric(ColumnType t) {
        return t == ColumnType.INT4 || t == ColumnType.INT8 || t == ColumnType.DECIMAL || t == ColumnType.FLOAT8;
    }

    /** The type two numeric types meet at, or {@code null} if they do not ({@code decimal} with {@code float8}). */
    static ColumnType common(ColumnType a, ColumnType b) {
        if (a == b) {
            return a;
        }
        if (a == ColumnType.FLOAT8 || b == ColumnType.FLOAT8) {
            ColumnType other = a == ColumnType.FLOAT8 ? b : a;
            return other == ColumnType.INT4 || other == ColumnType.INT8 ? ColumnType.FLOAT8 : null;
        }
        return rank(a) > rank(b) ? a : b;
    }

    private static int rank(ColumnType t) {
        return switch (t) {
            case INT4 -> 0;
            case INT8 -> 1;
            case DECIMAL -> 2;
            default -> throw new IllegalStateException(t + " is not numeric");
        };
    }

    /**
     * A non-null numeric value as {@code to}: exactly for an integer type or {@code decimal} (an error if it does not
     * fit, has a fraction, or is not finite), to the nearest value for {@code float8}.
     */
    static Object to(ColumnType to, Object v) {
        return switch (to) {
            case INT4 -> switch (v) {
                case Integer i -> i;
                case Long l -> exactInt(l);
                case BigDecimal d -> {
                    try {
                        yield d.intValueExact();
                    } catch (ArithmeticException e) {
                        throw new EvalException(d + " is not an int4");
                    }
                }
                case Double d -> exactInt(exactLong(d));
                default -> throw new IllegalStateException(v.getClass() + " is not numeric");
            };
            case INT8 -> switch (v) {
                case Integer i -> (long) i;
                case Long l -> l;
                case BigDecimal d -> {
                    try {
                        yield d.longValueExact();
                    } catch (ArithmeticException e) {
                        throw new EvalException(d + " is not an int8");
                    }
                }
                case Double d -> exactLong(d);
                default -> throw new IllegalStateException(v.getClass() + " is not numeric");
            };
            case DECIMAL -> switch (v) {
                case Integer i -> BigDecimal.valueOf(i);
                case Long l -> BigDecimal.valueOf(l);
                case BigDecimal d -> d;
                case Double d -> {
                    if (d.isNaN() || d.isInfinite()) {
                        throw new EvalException(d + " is not a decimal");
                    }
                    yield decimal(new BigDecimal(d));
                }
                default -> throw new IllegalStateException(v.getClass() + " is not numeric");
            };
            case FLOAT8 -> switch (v) {
                case Integer i -> (double) i;
                case Long l -> (double) l;
                case BigDecimal d -> d.doubleValue();
                case Double d -> d;
                default -> throw new IllegalStateException(v.getClass() + " is not numeric");
            };
            default -> throw new IllegalStateException(to + " is not numeric");
        };
    }

    /** A decimal result, refused if it has more digits than a column may hold. */
    static BigDecimal decimal(BigDecimal d) {
        if (d.precision() > ColumnType.MAX_DECIMAL_DIGITS) {
            throw new EvalException("a decimal of more than " + ColumnType.MAX_DECIMAL_DIGITS + " digits");
        }
        return d;
    }

    private static int exactInt(long l) {
        if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
            throw new EvalException(l + " is not an int4");
        }
        return (int) l;
    }

    private static long exactLong(double d) {
        if (d != Math.rint(d) || d < -0x1p63 || d >= 0x1p63) {
            throw new EvalException(d + " is not an integer");
        }
        return (long) d;
    }
}
