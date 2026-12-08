package dev.vexelray.knowledge.api;

import java.util.List;
import java.util.Objects;

/**
 * What a changefeed gives ({@link Changefeed}, slice 5 plan C-8): a commit's changes, rows of the snapshot it began
 * with, or a watermark.
 */
public sealed interface FeedEvent permits FeedEvent.Commit, FeedEvent.Rows, FeedEvent.Watermark {

    /**
     * One commit's changes to the feed's tables, together. Commits come in commit-timestamp order, each once.
     *
     * @param commitTs the commit's timestamp
     * @param changes  each row it wrote or deleted in the feed's tables, once each
     */
    record Commit(Timestamp commitTs, List<Change> changes) implements FeedEvent {

        public Commit {
            Objects.requireNonNull(commitTs, "commitTs");
            changes = List.copyOf(changes);
        }
    }

    /**
     * Rows as they were at the feed's start, for a feed subscribed {@link FeedOptions#withSnapshot() with its
     * snapshot}: they all come first, a page at a time, and a {@link Watermark} at {@code at} ends them.
     *
     * @param at   the snapshot, the feed's start
     * @param rows rows at {@code at}, none deleted
     */
    record Rows(Timestamp at, List<Change> rows) implements FeedEvent {

        public Rows {
            Objects.requireNonNull(at, "at");
            rows = List.copyOf(rows);
        }
    }

    /**
     * No change at or below {@code at} is still to come. Watermarks only rise. A read at {@code at} may be served now,
     * so {@code at} is a snapshot the feed's consumer holds whole, and may begin a transaction or a micro-commit at.
     *
     * @param at the watermark
     */
    record Watermark(Timestamp at) implements FeedEvent {

        public Watermark {
            Objects.requireNonNull(at, "at");
        }
    }
}
