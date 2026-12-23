package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Change;
import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedEvent;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.log.CommitRecord;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * A changefeed in process (slice 5 plan C-8, C-9): a {@link FeedLog.Tap}'s records, decoded into the rows of the feed's
 * tables, given in commit order, with the applied watermark after each batch. A tap that falls behind is replaced by one
 * from where this feed had reached, so its consumer sees no gap and no repeat.
 *
 * <p>Nothing above the applied watermark is given, so each commit's rows are decoded by the catalog at its timestamp
 * without waiting, and a {@link FeedEvent.Watermark} follows only what is at or below it.
 */
final class ShardFeed implements Changefeed {

    /** How many rows a page of the snapshot holds, and how many records are taken from the tap at once. */
    static final int PAGE = 1_000;

    private final Shard shard;
    private final FeedOptions options;
    private final Timestamp start;
    private FeedLog.Tap tap;
    private Timestamp position;
    private final ArrayDeque<FeedEvent> ready = new ArrayDeque<>();
    /** The catalog the rows are decoded by, or null to read it again at the next commit. */
    private Catalog.Schema schema;
    /** The snapshot's transaction while its rows are still to give, and where it is. */
    private Transaction snapshot;
    private Iterator<String> snapshotTables;
    private RowCursor cursor;
    private String cursorTable;
    private long reopened;
    private boolean closed;

    ShardFeed(Shard shard, FeedOptions options) {
        this.shard = shard;
        this.options = options;
        Timestamp now = shard.feeds.watermark();
        this.start = options.from() != null ? options.from() : now;
        Catalog.Schema at = shard.schema(now);
        for (String t : options.tables()) {
            if (!given(at.table(t).orElse(null))) {
                throw new EngineException("no table " + t);
            }
        }
        if (options.snapshot()) {
            if (start.isAfter(now)) {
                throw new EngineException("a feed's snapshot at " + start + " is above what the engine has applied, "
                        + now);
            }
            if (start.isBefore(shard.horizon())) {
                throw new EngineException("feed too old: its snapshot at " + start + " is below the GC horizon "
                        + shard.horizon());
            }
            snapshot = new Transaction(shard, shard.leader(), TxnOptions.snapshot(), start, Role.OWNER, null);
        }
        try {
            this.tap = shard.feeds.open(start);
        } catch (RuntimeException e) {
            if (snapshot != null) {
                snapshot.close();
            }
            throw e;
        }
        this.position = start;
    }

    /** Whether a feed may give a table's rows: one of the user's, not a space's storage. */
    static boolean given(Catalog.Table t) {
        return t != null && !t.def().name().startsWith(EmbeddingDef.STORAGE_PREFIX);
    }

    /** How many times the tap fell behind and was opened again from the log. */
    long reopened() {
        return reopened;
    }

    @Override
    public FeedEvent poll(Duration wait) {
        long until = System.nanoTime() + Math.max(0, wait.toNanos());
        while (true) {
            if (closed) {
                throw new EngineException("the changefeed is closed");
            }
            FeedEvent e = ready.poll();
            if (e != null) {
                return give(e);
            }
            long seen = tap.publishes();
            if (fill()) {
                continue;
            }
            long left = until - System.nanoTime();
            if (left <= 0) {
                return null;
            }
            tap.await(seen, left);
        }
    }

    private FeedEvent give(FeedEvent e) {
        switch (e) {
            case FeedEvent.Commit c -> position = c.commitTs();
            case FeedEvent.Watermark w -> position = Timestamp.max(position, w.at());
            case FeedEvent.Rows r -> {
            }
        }
        return e;
    }

    /** Puts what there is now on {@link #ready}: whether it took anything, given or not. */
    private boolean fill() {
        if (snapshot != null) {
            fillSnapshot();
            return true;
        }
        if (tap.lost()) {
            tap.close();
            tap = shard.feeds.open(position);      // throws if the window has passed meanwhile
            reopened++;
        }
        Timestamp w = shard.feeds.watermark();
        List<CommitRecord> records = tap.take(w, PAGE);
        for (CommitRecord r : records) {
            decode(r);
        }
        if (!records.isEmpty()) {
            return true;
        }
        if (w.isAfter(position)) {
            ready.add(new FeedEvent.Watermark(w));
            return true;
        }
        return false;
    }

    /** The next page of the snapshot's rows; once all are given, the watermark at the start that ends them. */
    private void fillSnapshot() {
        if (snapshotTables == null) {
            List<String> names = new ArrayList<>();
            for (Catalog.Table t : shard.schema(start).byName().values()) {
                if (given(t) && options.gives(t.def().name())) {
                    names.add(t.def().name());
                }
            }
            names.sort(null);
            snapshotTables = names.iterator();
        }
        if (cursor == null) {
            if (!snapshotTables.hasNext()) {
                snapshot.close();
                snapshot = null;
                ready.add(new FeedEvent.Watermark(start));
                return;
            }
            cursorTable = snapshotTables.next();
            cursor = snapshot.scan(cursorTable);
        }
        List<Change> page = new ArrayList<>();
        boolean more;
        while ((more = cursor.next()) && page.size() < PAGE - 1) {
            page.add(new Change(cursorTable, cursor.id(), cursor.row()));
        }
        if (more) {
            page.add(new Change(cursorTable, cursor.id(), cursor.row()));
        } else {
            cursor.close();
            cursor = null;
        }
        if (!page.isEmpty()) {
            ready.add(new FeedEvent.Rows(start, page));
        }
    }

    /** One record's changes to the feed's tables, as a commit, if it has any. */
    private void decode(CommitRecord r) {
        if (r.txnId() != FeedLog.OWN && !r.commitTs().isAfter(position)) {
            return;                                     // given before the tap was opened again
        }
        boolean catalog = false;
        boolean data = false;
        for (CommitRecord.Write w : r.writes()) {
            catalog |= FeedLog.catalog(w.objectId());
            data |= w.objectId() >= SystemObjects.FIRST_USER;
        }
        List<Change> changes = new ArrayList<>();
        if (data) {
            if (schema == null) {
                schema = shard.schema(r.commitTs());
            }
            for (CommitRecord.Write w : r.writes()) {
                Catalog.Table t = schema.byId().get(w.objectId());
                if (!given(t) || !options.gives(t.def().name())) {
                    continue;                           // an index, or a table this feed does not give
                }
                changes.add(new Change(t.def().name(), id(w.key()), row(t, w.value())));
            }
        }
        if (catalog) {
            schema = null;
        }
        if (!changes.isEmpty()) {
            ready.add(new FeedEvent.Commit(r.commitTs(), changes));
        }
    }

    private static Id id(byte[] key) {
        try {
            return (Id) Keys.decode(key).getLast();
        } catch (MalformedException | ClassCastException e) {
            throw new EngineException("a feed met a row key that is not an ID: " + e.getMessage(), e);
        }
    }

    private static Row row(Catalog.Table t, byte[] value) {
        if (value == null) {
            return null;
        }
        try {
            return RowCodec.decode(t.def().types(), value);
        } catch (MalformedException e) {
            throw new EngineException("a row of " + t.def().name() + " is damaged: " + e.getMessage(), e);
        }
    }

    @Override
    public Timestamp position() {
        return position;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        tap.close();
        if (cursor != null) {
            cursor.close();
        }
        if (snapshot != null) {
            snapshot.close();
        }
        ready.clear();
    }
}
