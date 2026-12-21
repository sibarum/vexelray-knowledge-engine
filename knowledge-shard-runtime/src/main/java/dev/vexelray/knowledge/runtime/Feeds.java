package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.Change;
import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.ChangeSpec;
import dev.vexelray.knowledge.wire.Changes;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.FeedLost;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.RowBytes;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Unsubscribe;
import dev.vexelray.knowledge.wire.Watermark;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Setting;
import dev.vexelray.runtime.api.Started;
import dev.vexelray.runtime.api.Stopping;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.core.Timer;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Overflow;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.PeerSender;
import sibarum.atchung.Sender;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The server's changefeeds (slice 5 plan §6.2, C-8, C-9): each client's feeds, by the numbers the client gave them,
 * each the engine's feed read on this daemon's thread and sent to the client that subscribed, a record at a time:
 * {@link Changes} for each commit, the snapshot's rows as changes at the start, and a {@link Watermark} after each
 * batch. Each record carries its number in its feed.
 *
 * <p><b>When.</b> The shard wakes this daemon as it publishes a batch, so a commit reaches a feed's client within a
 * frame. A feed with more than {@link #BURST} records waiting sends that many and wakes the daemon again, so one busy
 * feed holds up no other. Every {@code knowledge.feed.every} (100 ms) each feed sends its watermark, again if it has
 * not risen.
 *
 * <p><b>Never waiting for a client</b> (C-9). The engine's feed holds a bounded buffer and is taken up again from the
 * log when it overflows. A record the client's link cannot take is refused by the runtime, not waited for, and
 * reported as an {@link Overflow}, which this daemon hears (G9). Every feed of that client is then ended: what it would
 * send next is of no use past the gap, and ending it frees what it holds, the engine's buffer and the log it replays.
 * The client is told with {@link FeedLost}, sent again with backoff ({@link #LOST_AGAIN}) since the first may be
 * refused too, until the client unsubscribes it, which it does on hearing one, or its link ends. A client that sees a
 * gap in the numbers first resubscribes all the same. A feed that cannot go on, its start passed out of the window say,
 * is ended with {@link FeedLost} too.
 *
 * <p>Its own daemon, not {@link Sessions}': it wakes itself, and that needs a frame to pace it, where {@code Sessions}
 * runs back to back. A frame of a millisecond costs a feed at most that.
 */
@Daemon(name = "feeds", frame = "1ms")
public final class Feeds {

    /** The wake that sends this daemon round its feeds. */
    static final Wake FEEDS = new Wake("feeds");

    /** The most records sent of one feed in one round. */
    static final int BURST = 256;

    /** The longest wait between two {@link FeedLost} for a feed ended by an overflow, until its client unsubscribes. */
    static final Duration LOST_AGAIN = Duration.ofSeconds(10);

    /** A feed ended for an overflow, until its client says it heard: what to tell it again, and when. */
    private static final class Ended {
        final FeedLost lost;
        long gapNanos;
        long nextNanos;

        Ended(FeedLost lost, long gapNanos, long now) {
            this.lost = lost;
            this.gapNanos = gapNanos;
            this.nextNanos = now;
        }
    }

    /** One client's feed: the engine's, the number of its next record, and its last watermark sent. */
    private static final class Feed {
        final Changefeed source;
        long seq = 1;
        Timestamp watermark;
        long sentNanos = System.nanoTime();

        Feed(Changefeed source) {
            this.source = source;
        }
    }

    private final Engine engine;
    private final Shard shard;
    private final PeerSender<Began> began;
    private final PeerSender<Done> done;
    private final PeerSender<Refused> refused;
    private final PeerSender<Changes> changes;
    private final PeerSender<Watermark> watermarks;
    private final PeerSender<FeedLost> lost;
    private final Sender<Wake> wakes;
    private final Timer timer;
    private final Duration every;
    private final Logins logins;
    private Timer.Scheduled tick;
    private final Map<Peer, Map<Long, Feed>> feeds = new HashMap<>();
    private final Map<Peer, Map<Long, Ended>> ended = new HashMap<>();
    /** Each table's column types this round, read once a round. */
    private final Map<String, List<ColumnType>> types = new HashMap<>();

    public Feeds(@Local Engine engine, @Local Shard shard, PeerSender<Began> began, PeerSender<Done> done,
                 PeerSender<Refused> refused, PeerSender<Changes> changes, PeerSender<Watermark> watermarks,
                 PeerSender<FeedLost> lost, Sender<Wake> wakes, @Local Timer timer,
                 @Setting(value = "knowledge.feed.every", def = "100ms") String every,
                 @Local Logins logins) {
        this.logins = logins;
        this.engine = engine;
        this.shard = shard;
        this.began = began;
        this.done = done;
        this.refused = refused;
        this.changes = changes;
        this.watermarks = watermarks;
        this.lost = lost;
        this.wakes = wakes;
        this.timer = timer;
        this.every = Durations.parse(every);
    }

    @Started
    public void started() {
        shard.feeds().onReady(() -> wakes.send(FEEDS));
        tick = timer.every(every, Wake.TOPIC, FEEDS);
    }

    @Stopping
    public void stopping() {
        shard.feeds().onReady(() -> { });
        if (tick != null) {
            tick.cancel();
        }
        feeds.values().forEach(m -> m.values().forEach(f -> f.source.close()));
        feeds.clear();
        ended.clear();
    }

    /**
     * Requests from peers not logged in yet, by peer, in the order heard: run once {@link Sessions} has logged the
     * peer in, which each round looks for (G3). A connect end sends what its client sent while the link was down
     * before the new session's {@code Hello}, so a resubscription can come first.
     */
    private final Map<Peer, List<Runnable>> waiting = new HashMap<>();

    private boolean later(Peer from, Runnable request) {
        if (logins.get(from) != null) {
            return false;
        }
        List<Runnable> mine = waiting.computeIfAbsent(from, p -> new ArrayList<>());
        if (mine.size() < Sessions.MAILBOX) {
            mine.add(request);
        }
        return true;
    }

    /** Runs what waited for each peer now logged in. */
    private void loggedIn() {
        for (Iterator<Map.Entry<Peer, List<Runnable>>> it = waiting.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Peer, List<Runnable>> e = it.next();
            if (logins.get(e.getKey()) != null) {
                it.remove();
                e.getValue().forEach(Runnable::run);
            }
        }
    }

    /** A client's feeds end with its link. */
    @Subscribe(capacity = Sessions.MAILBOX)
    public void link(LinkState state) {
        if (state.state().equals(LinkState.LOST) || state.state().equals(LinkState.CLOSED)) {
            feeds.entrySet().removeIf(e -> {
                if (!e.getKey().name().equals(state.runtime())) {
                    return false;
                }
                e.getValue().values().forEach(f -> f.source.close());
                return true;
            });
            ended.keySet().removeIf(p -> p.name().equals(state.runtime()));
            waiting.keySet().removeIf(p -> p.name().equals(state.runtime()));
        }
    }

    /**
     * A record for a client was refused (G9): every feed of that client is ended, and the client told, from the next
     * round on. A refusal of anything else is not a feed's.
     */
    @Subscribe(capacity = Sessions.MAILBOX)
    public void overflow(Overflow o) {
        String topic = o.topic();
        if (!topic.equals(Changes.TOPIC.name()) && !topic.equals(Watermark.TOPIC.name())
                && !topic.equals(FeedLost.TOPIC.name())) {
            return;
        }
        Peer peer = null;
        for (Peer p : feeds.keySet()) {
            if (p.name().equals(o.peer().name())) {          // by its link's name, as {@link #link} is
                peer = p;
            }
        }
        if (peer == null) {
            return;
        }
        Map<Long, Feed> mine = feeds.remove(peer);
        long now = System.nanoTime();
        Map<Long, Ended> theirs = ended.computeIfAbsent(peer, p -> new HashMap<>());
        mine.forEach((no, f) -> {
            theirs.put(no, new Ended(new FeedLost(f.seq++, no, Specs.stamp(f.source.position())), every.toNanos(),
                    now + every.toNanos()));
            f.source.close();
        });
    }

    /** Opens feed {@code feed} of the client, answered with its start (C-8). */
    @Subscribe(capacity = Sessions.MAILBOX)
    public void subscribe(dev.vexelray.knowledge.wire.Subscribe s, Peer from) {
        if (later(from, () -> subscribe(s, from))) {
            return;
        }
        Changefeed f;
        try {
            Logins.Login login = logins.get(from);
            Map<Long, Feed> mine = feeds.computeIfAbsent(from, p -> new HashMap<>());
            if (mine.containsKey(s.feed())) {
                throw new EngineException("feed " + s.feed() + " is already open in this session");
            }
            f = login.engine().feed(new FeedOptions(Set.copyOf(s.tables()), Specs.timestamp(s.from()), s.snapshot()));
            mine.put(s.feed(), new Feed(f));
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(s.id(), e));
            return;
        }
        began.send(from, new Began(s.id(), Specs.stamp(f.position())));
        wakes.send(FEEDS);
    }

    @Subscribe(capacity = Sessions.MAILBOX)
    public void unsubscribe(Unsubscribe u, Peer from) {
        if (later(from, () -> unsubscribe(u, from))) {
            return;
        }
        Map<Long, Feed> mine = feeds.get(from);
        Feed f = mine == null ? null : mine.remove(u.feed());
        if (f != null) {
            f.source.close();
        }
        Map<Long, Ended> theirs = ended.get(from);
        if (theirs != null && theirs.remove(u.feed()) != null && theirs.isEmpty()) {
            ended.remove(from);
        }
        done.send(from, new Done(u.id()));
    }

    /** One round of every client's feeds: what each has now, up to {@link #BURST} records of each. */
    @Subscribe(key = "feeds")
    public void wake(Wake w) {
        if (!waiting.isEmpty()) {
            loggedIn();
        }
        types.clear();
        boolean more = false;
        long now = System.nanoTime();
        for (Map.Entry<Peer, Map<Long, Feed>> client : feeds.entrySet()) {
            for (Iterator<Map.Entry<Long, Feed>> it = client.getValue().entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Long, Feed> e = it.next();
                Feed f = e.getValue();
                try {
                    more |= drain(client.getKey(), e.getKey(), f);
                } catch (RuntimeException x) {
                    it.remove();
                    lost.send(client.getKey(), new FeedLost(f.seq++, e.getKey(), Specs.stamp(f.source.position())));
                    f.source.close();
                    continue;
                }
                if (f.watermark != null && now - f.sentNanos >= every.toNanos()) {
                    send(client.getKey(), e.getKey(), f, new FeedEvent.Watermark(f.watermark));
                }
            }
        }
        for (Map.Entry<Peer, Map<Long, Ended>> client : ended.entrySet()) {
            for (Ended e : client.getValue().values()) {
                if (now - e.nextNanos >= 0) {
                    lost.send(client.getKey(), e.lost);
                    e.gapNanos = Math.min(e.gapNanos * 2, LOST_AGAIN.toNanos());
                    e.nextNanos = now + e.gapNanos;
                }
            }
        }
        if (more) {
            wakes.send(FEEDS);
        }
    }

    /** Sends what one feed has now, up to {@link #BURST}: whether it may have more. */
    private boolean drain(Peer peer, long feed, Feed f) {
        for (int i = 0; i < BURST; i++) {
            FeedEvent e = f.source.poll(Duration.ZERO);
            if (e == null) {
                return false;
            }
            send(peer, feed, f, e);
        }
        return true;
    }

    private void send(Peer peer, long feed, Feed f, FeedEvent e) {
        switch (e) {
            case FeedEvent.Commit c -> changes.send(peer, new Changes(f.seq++, feed, Specs.stamp(c.commitTs()),
                    specs(c.changes())));
            case FeedEvent.Rows r -> changes.send(peer, new Changes(f.seq++, feed, Specs.stamp(r.at()),
                    specs(r.rows())));
            case FeedEvent.Watermark m -> {
                watermarks.send(peer, new Watermark(f.seq++, feed, Specs.stamp(m.at())));
                f.watermark = m.at();
            }
        }
        f.sentNanos = System.nanoTime();
    }

    private List<ChangeSpec> specs(List<Change> changes) {
        List<ChangeSpec> out = new ArrayList<>(changes.size());
        for (Change c : changes) {
            RowBytes row = null;
            if (c.row() != null) {
                // A row written before a column was added has fewer values than its table has columns now.
                List<ColumnType> all = types.computeIfAbsent(c.table(), t -> engine.table(t).map(TableDef::types)
                        .orElseThrow(() -> new EngineException("table " + t + " does not exist")));
                row = Specs.row(all.subList(0, Math.min(all.size(), c.row().size())), c.row());
            }
            out.add(new ChangeSpec(c.table(), Specs.id(c.id()), row));
        }
        return out;
    }
}
