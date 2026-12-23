package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.Change;
import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.ChangeSpec;
import dev.vexelray.knowledge.wire.Changes;
import dev.vexelray.knowledge.wire.FeedLost;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Unsubscribe;
import dev.vexelray.knowledge.wire.Watermark;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * A changefeed over a link (slice 5 plan §6.3, C-8, C-9): the server's feed of this client's session, its records
 * queued here as {@link ClientLink} hears them, and taken by the caller's thread.
 *
 * <p><b>Taken up again.</b> The feed this listens to may end before its caller does: the link dropped and its session
 * with it, the server ended it ({@link FeedLost}) because this client's link could not take its records, a record is
 * missing (its number skipped), or the caller fell further behind than {@link #BUFFER} events. Then this stops
 * listening, and once its caller has read what is queued it subscribes again, as a new feed, from where what it had
 * queued reached. So the caller sees no gap and no repeat, only a pause. A feed still giving its snapshot's rows
 * subscribes again with the snapshot and skips the rows it has. Only a refusal, such as a start the window has since
 * passed, ends it: {@link #poll} throws.
 */
final class ClientChangefeed implements Changefeed {

    /** The most events queued for the caller; past it the feed is dropped, and taken up again once they are read. */
    static final int BUFFER = 10_000;

    private final ClientEngine engine;
    private final List<String> tables;
    private final Object lock = new Object();
    /** Guarded by {@code lock}: what the caller has still to read. */
    private final ArrayDeque<FeedEvent> queue = new ArrayDeque<>();
    /** Guarded by {@code lock}: the server's feed listened to, or -1 while none. */
    private long feed = -1;
    /** Guarded by {@code lock}: the number of the next record of {@link #feed}. */
    private long seq = 1;
    /** Guarded by {@code lock}: where what is queued reaches; a new feed starts from here. */
    private Timestamp received;
    /** Guarded by {@code lock}: whether the snapshot's rows are still coming. */
    private boolean inSnapshot;
    /** Guarded by {@code lock}: rows of the snapshot queued, and how many a new feed's are to be skipped. */
    private long rows;
    private long skip;
    /** Guarded by {@code lock}: whether to subscribe again once the caller has read what is queued. */
    private boolean behind;
    private EngineException failure;
    private boolean closed;
    private long resubscribes;
    /** The caller's. */
    private Timestamp position;

    ClientChangefeed(ClientEngine engine, FeedOptions options) {
        this.engine = engine;
        this.tables = List.copyOf(options.tables());
        this.inSnapshot = options.snapshot();
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(engine.within);
        Began b = null;
        while (b == null) {
            long no = engine.nextFeed();
            synchronized (lock) {
                feed = no;
                seq = 1;
                behind = false;
                queue.clear();
                rows = 0;
                received = null;
                inSnapshot = options.snapshot();
            }
            engine.link.feeds.put(no, this);
            try {
                b = subscribe(no, options.from(), options.snapshot());
            } catch (RuntimeException e) {
                engine.link.feeds.remove(no);
                // The link dropped before it was told where it starts, so it starts afresh once the link is back.
                if (!ClientLink.FEED_LOST.equals(e.getMessage()) || System.nanoTime() >= until) {
                    throw e;
                }
            }
        }
        Timestamp start = Specs.timestamp(b.snapshot());
        synchronized (lock) {
            if (received == null) {
                received = start;
            }
        }
        position = start;
    }

    private Began subscribe(long no, Timestamp from, boolean snapshot) {
        long within = engine.within;
        return engine.link.ask(Began.class, within, id -> new dev.vexelray.knowledge.wire.Subscribe(id, within, no,
                tables, Specs.stamp(from), snapshot));
    }

    /** How many times this has subscribed again. */
    long resubscribes() {
        synchronized (lock) {
            return resubscribes;
        }
    }

    // ---- the link's ----

    void changes(Changes c) {
        synchronized (lock) {
            if (!next(c.feed(), c.seq())) {
                return;
            }
            Timestamp ts = Specs.timestamp(c.commitTs());
            List<Change> changes = new ArrayList<>(c.changes().size());
            for (ChangeSpec s : c.changes()) {
                if (inSnapshot && skip > 0) {
                    skip--;
                    continue;
                }
                changes.add(new Change(s.table(), Specs.id(s.rowId()), s.row() == null ? null : Specs.row(s.row())));
            }
            if (inSnapshot) {
                rows += changes.size();
                if (!changes.isEmpty()) {
                    queue.add(new FeedEvent.Rows(ts, changes));
                }
            } else {
                queue.add(new FeedEvent.Commit(ts, changes));
                received = ts;
                engine.sawAt(ts);
            }
            full();
        }
    }

    void watermark(Watermark w) {
        synchronized (lock) {
            if (!next(w.feed(), w.seq())) {
                return;
            }
            Timestamp ts = Specs.timestamp(w.at());
            if (!inSnapshot && received != null && !ts.isAfter(received)) {
                return;                         // sent again, not risen: it shows only that nothing went missing
            }
            inSnapshot = false;
            queue.add(new FeedEvent.Watermark(ts));
            received = received == null || ts.isAfter(received) ? ts : received;
            engine.sawAt(ts);
            full();
        }
    }

    void lost(FeedLost l) {
        synchronized (lock) {
            if (l.feed() == feed) {
                drop(true);                     // unsubscribing says it heard, so the server stops retelling it
            }
        }
    }

    /** The link dropped: the server ended this session's feeds with it. */
    void dropped() {
        synchronized (lock) {
            if (feed != -1) {
                drop(false);
            }
        }
    }

    /** The link ended for good. */
    void ended(String why) {
        synchronized (lock) {
            if (failure == null) {
                failure = new EngineException("link lost: " + why);
            }
            feed = -1;
            behind = false;
            lock.notifyAll();
        }
    }

    /** Guarded by {@code lock}: whether a record is the next of the feed listened to; a gap drops the feed. */
    private boolean next(long of, long number) {
        if (of != feed) {
            return false;                       // a feed dropped since
        }
        if (number != seq) {
            drop(true);
            return false;
        }
        seq++;
        lock.notifyAll();
        return true;
    }

    /** Guarded by {@code lock}: past the buffer, the feed is dropped until the caller has read what is queued. */
    private void full() {
        if (queue.size() > BUFFER) {
            drop(true);
        }
    }

    /** Guarded by {@code lock}: stops listening, telling the server if it still has the feed. */
    private void drop(boolean tell) {
        long was = feed;
        engine.link.feeds.remove(was);
        feed = -1;
        behind = true;
        lock.notifyAll();
        if (tell) {
            long within = engine.within;
            engine.link.send(id -> new Unsubscribe(id, within, was));     // its answer is waited for by nobody
        }
    }

    // ---- the caller's ----

    @Override
    public FeedEvent poll(Duration wait) {
        long until = System.nanoTime() + Math.max(0, wait.toNanos());
        while (true) {
            synchronized (lock) {
                if (closed) {
                    throw new EngineException("the changefeed is closed");
                }
                FeedEvent e = queue.poll();
                if (e != null) {
                    return give(e);
                }
                if (failure != null) {
                    throw new EngineException(failure.getMessage(), failure);
                }
                if (!behind) {
                    long left = until - System.nanoTime();
                    if (left <= 0) {
                        return null;
                    }
                    try {
                        lock.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
                    } catch (InterruptedException x) {
                        Thread.currentThread().interrupt();
                        throw new EngineException("interrupted waiting for a feed", x);
                    }
                    continue;
                }
            }
            again();
        }
    }

    private FeedEvent give(FeedEvent e) {
        switch (e) {
            case FeedEvent.Commit c -> position = c.commitTs();
            case FeedEvent.Watermark w -> position = w.at().isAfter(position) ? w.at() : position;
            case FeedEvent.Rows r -> {
            }
        }
        return e;
    }

    /** Subscribes again from where what was queued reached, as a new feed. */
    private void again() {
        long no = engine.nextFeed();
        Timestamp from;
        boolean snapshot;
        synchronized (lock) {
            if (!behind || closed) {
                return;
            }
            from = received;
            snapshot = inSnapshot;
            skip = snapshot ? rows : 0;
            feed = no;
            seq = 1;
            behind = false;
            engine.link.feeds.put(no, this);
        }
        try {
            subscribe(no, from, snapshot);
            engine.link.resubscribed.incrementAndGet();
            synchronized (lock) {
                resubscribes++;
            }
        } catch (EngineException e) {
            synchronized (lock) {
                engine.link.feeds.remove(no);
                if (feed == no) {
                    feed = -1;
                    if (String.valueOf(e.getMessage()).startsWith("link lost") && failure == null) {
                        behind = true;              // the link dropped meanwhile: again, once it is back
                    } else if (failure == null) {
                        failure = e;
                    }
                }
            }
        }
    }

    @Override
    public Timestamp position() {
        return position;
    }

    @Override
    public void close() {
        long was;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            was = feed;
            feed = -1;
            queue.clear();
            lock.notifyAll();
        }
        if (was != -1) {
            engine.link.feeds.remove(was);
            long within = engine.within;
            engine.link.send(id -> new Unsubscribe(id, within, was));
        }
    }
}
