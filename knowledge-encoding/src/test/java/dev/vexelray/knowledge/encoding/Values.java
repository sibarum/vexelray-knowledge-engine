package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

/**
 * Random values of every column type, weighted toward the edges, and each type's value order written independently
 * of the encoding: the specification the encoding is tested against.
 */
final class Values {

    private Values() {
    }

    /** The types a key may hold: every type with an order. */
    static final List<ColumnType> TYPES = Arrays.stream(ColumnType.values()).filter(ColumnType::isOrdered).toList();

    /** Every type, as a row may hold. */
    static final List<ColumnType> ROW_TYPES = List.of(ColumnType.values());

    static final BigDecimal[] DECIMALS = {BigDecimal.ZERO, new BigDecimal("0.00"), BigDecimal.ONE, new BigDecimal("1.0"),
            new BigDecimal("-1"), new BigDecimal("0.1"), new BigDecimal("0.105"), new BigDecimal("-0.105"),
            new BigDecimal("0.11"), new BigDecimal("10"), new BigDecimal("1E+1"), new BigDecimal("99.99"),
            new BigDecimal("100"), new BigDecimal("-100.0"), new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE),
            new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE + 1), new BigDecimal(BigInteger.ONE.negate(), Integer.MIN_VALUE + 1),
            new BigDecimal("9".repeat(1000)), new BigDecimal("-" + "9".repeat(999) + "8")};

    static final String[] TEXT_PIECES = {"", "a", "b", "ab", "\0", "\0\0", "\u0001", "\u007F", "ÿ", "ࠀ",
            "", "￿", "𐀀", "😀", "􏿿", "z"};

    static final byte[] BYTE_PIECES = {0x00, 0x01, 0x7F, (byte) 0x80, (byte) 0xFE, (byte) 0xFF, 0x41};

    /** A random value of {@code type}, {@code null} one time in eight. */
    static Object random(ColumnType type, Random r) {
        return r.nextInt(8) == 0 ? null : nonNull(type, r);
    }

    /** A random non-null value of {@code type}. Half the time from a small pool, so equal values are common. */
    static Object nonNull(ColumnType type, Random r) {
        boolean small = r.nextBoolean();
        return switch (type) {
            case BOOL -> r.nextBoolean();
            case INT4 -> small ? pick(r, Integer.MIN_VALUE, -1, 0, 1, Integer.MAX_VALUE) : r.nextInt();
            case INT8 -> small ? pick(r, Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE) : r.nextLong();
            case FLOAT8 -> small
                    ? pick(r, Double.NEGATIVE_INFINITY, -Double.MAX_VALUE, -1.0, -Double.MIN_VALUE, -0.0, 0.0,
                    Double.MIN_VALUE, 1.0, Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NaN)
                    : r.nextInt(4) == 0 ? Double.longBitsToDouble(r.nextLong()) : r.nextGaussian() * 1e6;
            case TEXT -> {
                StringBuilder s = new StringBuilder();
                int n = r.nextInt(small ? 3 : 6);
                for (int i = 0; i < n; i++) {
                    s.append(TEXT_PIECES[r.nextInt(small ? 6 : TEXT_PIECES.length)]);
                }
                yield s.toString();
            }
            case BYTES -> {
                byte[] b = new byte[r.nextInt(small ? 3 : 6)];
                for (int i = 0; i < b.length; i++) {
                    b[i] = small ? BYTE_PIECES[r.nextInt(3)] : r.nextInt(3) == 0 ? (byte) r.nextInt()
                            : BYTE_PIECES[r.nextInt(BYTE_PIECES.length)];
                }
                yield b;
            }
            case UUID -> small ? new UUID(pick(r, 0L, -1L, Long.MIN_VALUE), pick(r, 0L, -1L, 1L))
                    : new UUID(r.nextLong(), r.nextLong());
            case TIMESTAMP -> ColumnType.fromMicros(small ? pick(r, Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)
                    : r.nextLong());
            case ID -> small
                    ? Id.of(pick(r, 0L, 1L, Id.MAX_TIMESTAMP), pick(r, 0, 1, 0xFFFF), pick(r, 0, 0xFFFF),
                    pick(r, 0, 0xFFFF))
                    : Id.of(r.nextLong() >>> 16, r.nextInt(0x10000), r.nextInt(0x10000), r.nextInt(0x10000));
            case DECIMAL -> small ? DECIMALS[r.nextInt(DECIMALS.length)] : randomDecimal(r);
            case JSON -> randomJson(r, 3);
            default -> {
                List<Object> items = new ArrayList<>();
                int n = r.nextInt(small ? 3 : 5);
                for (int i = 0; i < n; i++) {
                    items.add(random(type.elementType(), r));
                }
                yield items;
            }
        };
    }

    /** {@code type}'s value order, {@code null} first, as {@link ColumnType} documents it. */
    static int compare(ColumnType type, Object a, Object b) {
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : -1) : 1;
        }
        return switch (type) {
            case BOOL -> Boolean.compare((Boolean) a, (Boolean) b);
            case INT4 -> Integer.compare((Integer) a, (Integer) b);
            case INT8 -> Long.compare((Long) a, (Long) b);
            case FLOAT8 -> Double.compare((Double) a, (Double) b);
            case TEXT -> Arrays.compare(((String) a).codePoints().toArray(), ((String) b).codePoints().toArray());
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
            default -> {
                List<?> x = (List<?>) a;
                List<?> y = (List<?>) b;
                for (int i = 0; i < Math.min(x.size(), y.size()); i++) {
                    int c = compare(type.elementType(), x.get(i), y.get(i));
                    if (c != 0) {
                        yield c;
                    }
                }
                yield Integer.compare(x.size(), y.size());
            }
        };
    }

    /** Tuples in order part by part, a proper prefix first. */
    static int compare(List<ColumnType> types, List<?> a, List<?> b) {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            int c = compare(types.get(i), a.get(i), b.get(i));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(a.size(), b.size());
    }

    /** Equal values, with {@code byte[]} by content, decimals by value and arrays element by element. */
    static boolean same(Object a, Object b) {
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof BigDecimal x && b instanceof BigDecimal y) {
            return x.compareTo(y) == 0;
        }
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int i = 0; i < x.size(); i++) {
                if (!same(x.get(i), y.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(a, b);
    }

    static BigDecimal randomDecimal(Random r) {
        BigInteger unscaled = new BigInteger(1 + r.nextInt(r.nextInt(8) == 0 ? 400 : 40), r);
        if (r.nextBoolean()) {
            unscaled = unscaled.negate();
        }
        if (r.nextInt(4) == 0) {
            unscaled = unscaled.multiply(BigInteger.TEN.pow(r.nextInt(4)));
        }
        return new BigDecimal(unscaled, r.nextInt(60) - 30);
    }

    static Json randomJson(Random r, int depth) {
        int kind = r.nextInt(depth > 0 ? 7 : 5);
        return switch (kind) {
            case 0 -> Json.NULL;
            case 1 -> Json.of(r.nextBoolean());
            case 2 -> Json.of(r.nextBoolean() ? DECIMALS[r.nextInt(14)] : randomDecimal(r));
            case 3, 4 -> Json.of((String) nonNull(ColumnType.TEXT, r));
            case 5 -> {
                List<Json> items = new ArrayList<>();
                for (int i = r.nextInt(4); i > 0; i--) {
                    items.add(randomJson(r, depth - 1));
                }
                yield new Json.Arr(items);
            }
            default -> {
                Map<String, Json> fields = new LinkedHashMap<>();
                for (int i = r.nextInt(4); i > 0; i--) {
                    fields.put((String) nonNull(ColumnType.TEXT, r), randomJson(r, depth - 1));
                }
                yield new Json.Obj(fields);
            }
        };
    }

    /** Random key types: every type with an order. */
    static List<ColumnType> randomTypes(Random r, int min, int max) {
        return randomOf(TYPES, r, min, max);
    }

    /** Random row types: every type. */
    static List<ColumnType> randomRowTypes(Random r, int min, int max) {
        return randomOf(ROW_TYPES, r, min, max);
    }

    private static List<ColumnType> randomOf(List<ColumnType> from, Random r, int min, int max) {
        List<ColumnType> types = new ArrayList<>();
        int n = min + r.nextInt(max - min + 1);
        for (int i = 0; i < n; i++) {
            types.add(from.get(r.nextInt(from.size())));
        }
        return types;
    }

    static List<Object> randomValues(List<ColumnType> types, Random r) {
        List<Object> values = new ArrayList<>();
        for (ColumnType t : types) {
            values.add(random(t, r));
        }
        return values;
    }

    @SafeVarargs
    private static <T> T pick(Random r, T... options) {
        return options[r.nextInt(options.length)];
    }
}
