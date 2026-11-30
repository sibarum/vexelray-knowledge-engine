package dev.vexelray.knowledge.api;

import java.util.Arrays;
import java.util.List;

/**
 * A row's column values, in column order, without its entity ID. Values are those of {@link ColumnType}, or
 * {@code null}. A row is immutable: {@code byte[]} values, alone or in arrays, are copied in and out.
 *
 * <p>This is the storage view. The typed object model (slice 2) sits above it, and a columnar in-memory layout may
 * sit beside it (architecture.md §17 Q12), so code above the storage layer should not assume rows.
 */
public final class Row {

    private final Object[] values;

    private Row(Object[] values) {
        this.values = values;
    }

    /** A row of these values, in column order. */
    public static Row of(Object... values) {
        Object[] copy = values.clone();
        for (int i = 0; i < copy.length; i++) {
            copy[i] = ColumnType.copy(copy[i]);
        }
        return new Row(copy);
    }

    /** A row of these values, in column order. */
    public static Row of(List<?> values) {
        return of(values.toArray());
    }

    /** The number of values. */
    public int size() {
        return values.length;
    }

    /** The value of column {@code i}; a {@code byte[]}, or an array holding them, is a copy. */
    public Object get(int i) {
        Object v = values[i];
        return v instanceof byte[] || v instanceof List<?> ? ColumnType.copy(v) : v;
    }

    /** Whether column {@code i} is {@code null}. */
    public boolean isNull(int i) {
        return values[i] == null;
    }

    /** Equal values, with {@code byte[]} compared by content, alone or in arrays. */
    @Override
    public boolean equals(Object o) {
        if (!(o instanceof Row r) || r.values.length != values.length) {
            return false;
        }
        for (int i = 0; i < values.length; i++) {
            if (!same(values[i], r.values[i])) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int h = 1;
        for (Object v : values) {
            h = 31 * h + hash(v);
        }
        return h;
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) {
            out.append(i == 0 ? "" : ", ").append(show(values[i]));
        }
        return out.append(']').toString();
    }

    private static boolean same(Object a, Object b) {
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.equals(x, y);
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
        return java.util.Objects.equals(a, b);
    }

    private static int hash(Object v) {
        if (v instanceof byte[] b) {
            return Arrays.hashCode(b);
        }
        if (v instanceof List<?> l) {
            int h = 1;
            for (Object e : l) {
                h = 31 * h + hash(e);
            }
            return h;
        }
        return java.util.Objects.hashCode(v);
    }

    private static String show(Object v) {
        if (v instanceof byte[] b) {
            return Arrays.toString(b);
        }
        if (v instanceof List<?> l) {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < l.size(); i++) {
                out.append(i == 0 ? "" : ", ").append(show(l.get(i)));
            }
            return out.append(']').toString();
        }
        return String.valueOf(v);
    }
}
