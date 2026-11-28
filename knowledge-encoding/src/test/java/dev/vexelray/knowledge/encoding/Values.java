package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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

    static final List<ColumnType> TYPES = List.of(ColumnType.values());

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

    /** Equal values, with {@code byte[]} by content. */
    static boolean same(Object a, Object b) {
        return a instanceof byte[] x && b instanceof byte[] y ? Arrays.equals(x, y) : Objects.equals(a, b);
    }

    static List<ColumnType> randomTypes(Random r, int min, int max) {
        List<ColumnType> types = new ArrayList<>();
        int n = min + r.nextInt(max - min + 1);
        for (int i = 0; i < n; i++) {
            types.add(TYPES.get(r.nextInt(TYPES.size())));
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
