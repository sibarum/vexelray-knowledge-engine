package dev.vexelray.knowledge.api;

import java.util.Arrays;
import java.util.List;

/**
 * Which entries of a secondary index a scan covers, in index order (slice 1 plan §6). Values are compared in their
 * column types' value order ({@link ColumnType}), {@code null} first.
 */
public sealed interface KeyRange {

    /** Every entry. */
    static KeyRange all() {
        return new All();
    }

    /** Entries whose first columns equal {@code values}, one per column from the first; any later columns are free. */
    static KeyRange equal(Object... values) {
        return new Equal(Arrays.asList(values));
    }

    /**
     * Entries from {@code from} inclusive to {@code to} exclusive, each a tuple of the first columns' values. An entry
     * whose first columns equal {@code to} is excluded, whatever its later columns.
     */
    static KeyRange between(List<?> from, List<?> to) {
        return new Between(from, to);
    }

    /** Entries whose first column, a {@code text} column, starts with {@code prefix}. */
    static KeyRange prefix(String prefix) {
        return new TextPrefix(prefix);
    }

    record All() implements KeyRange {
    }

    record Equal(List<Object> values) implements KeyRange {
        public Equal {
            values = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(values));
        }
    }

    record Between(List<?> from, List<?> to) implements KeyRange {
        public Between {
            from = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(from));
            to = java.util.Collections.unmodifiableList(new java.util.ArrayList<>(to));
        }
    }

    record TextPrefix(String prefix) implements KeyRange {
    }
}
