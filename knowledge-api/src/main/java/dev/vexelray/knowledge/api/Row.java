package dev.vexelray.knowledge.api;

import java.util.Arrays;
import java.util.List;

/**
 * A row's column values, in column order, without its entity ID. Values are those of {@link ColumnType}, or
 * {@code null}. A row is immutable: {@code byte[]} values are copied in and out.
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
            if (copy[i] instanceof byte[] b) {
                copy[i] = b.clone();
            }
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

    /** The value of column {@code i}; a {@code byte[]} is a copy. */
    public Object get(int i) {
        Object v = values[i];
        return v instanceof byte[] b ? b.clone() : v;
    }

    /** Whether column {@code i} is {@code null}. */
    public boolean isNull(int i) {
        return values[i] == null;
    }

    /** Equal values, with {@code byte[]} compared by content. */
    @Override
    public boolean equals(Object o) {
        return o instanceof Row r && Arrays.deepEquals(values, r.values);
    }

    @Override
    public int hashCode() {
        return Arrays.deepHashCode(values);
    }

    @Override
    public String toString() {
        return Arrays.deepToString(values);
    }
}
