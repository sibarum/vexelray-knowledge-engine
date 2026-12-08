package dev.vexelray.knowledge.api;

import java.util.Objects;
import java.util.Set;

/**
 * What a changefeed gives ({@link Engine#feed}, slice 5 plan C-8).
 *
 * @param tables       the tables whose changes it gives; every table if empty
 * @param from         it gives the changes committed after this, or after the engine's applied watermark now if null
 * @param snapshot     whether it first gives the rows of its tables at {@code from} ({@link FeedEvent.Rows})
 */
public record FeedOptions(Set<String> tables, Timestamp from, boolean snapshot) {

    public FeedOptions {
        tables = Set.copyOf(tables);
    }

    /** Every table's changes, from now. */
    public static FeedOptions now() {
        return new FeedOptions(Set.of(), null, false);
    }

    /** Every table's changes committed after {@code from}. */
    public static FeedOptions from(Timestamp from) {
        return new FeedOptions(Set.of(), Objects.requireNonNull(from, "from"), false);
    }

    /** The same, of only these tables. */
    public FeedOptions tables(String... tables) {
        return new FeedOptions(Set.of(tables), from, snapshot);
    }

    /** The same, first giving the rows at the start. */
    public FeedOptions withSnapshot() {
        return new FeedOptions(tables, from, true);
    }

    /** Whether it gives {@code table}'s changes. */
    public boolean gives(String table) {
        return tables.isEmpty() || tables.contains(table);
    }
}
