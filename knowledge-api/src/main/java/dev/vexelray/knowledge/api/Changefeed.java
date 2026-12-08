package dev.vexelray.knowledge.api;

import java.time.Duration;

/**
 * A changefeed (architecture.md §7.2; slice 5 plan C-8, C-9): every change committed to its tables after its start, in
 * commit-timestamp order, each commit's changes together ({@link FeedEvent.Commit}), with watermarks
 * ({@link FeedEvent.Watermark}) that promise nothing at or below them is still to come.
 *
 * <pre>{@code
 * try (Changefeed f = engine.feed(FeedOptions.from(t).tables("item"))) {
 *     for (FeedEvent e; running; ) {
 *         if ((e = f.poll(Duration.ofMillis(100))) instanceof FeedEvent.Commit c) {
 *             apply(c);
 *         }
 *     }
 * }
 * }</pre>
 *
 * <p><b>From the past.</b> The engine keeps its log for a feed window ({@code knowledge.feed.window}, 5 minutes by
 * default), so a feed may start that far back. One from further back is refused as too old.
 *
 * <p><b>Falling behind</b> (C-9). The engine never waits for a feed's consumer. A feed that falls further behind than
 * its buffer ({@code knowledge.feed.buffer}) is dropped and taken up again from its {@link #position()}, from the log:
 * its consumer sees no gap and no repeat, only a pause, unless the window has passed meanwhile, when {@link #poll}
 * throws. Over a link the same holds through a lost link, a restart of the server inside the window, and a client that
 * reads slower than the server sends.
 *
 * <p>Read by one thread at a time.
 */
public interface Changefeed extends AutoCloseable {

    /**
     * The next event, waiting at most {@code wait} for one.
     *
     * @return the event, or null if none came in time
     * @throws EngineException if the feed cannot go on: closed, or dropped and its position since gone from the window
     */
    FeedEvent poll(Duration wait);

    /**
     * Where the feed has reached: the latest commit timestamp or watermark it has given, or its start. Every change to
     * its tables committed at or below it has been given, since no two commits share a timestamp.
     */
    Timestamp position();

    /** Ends the feed. */
    @Override
    void close();
}
