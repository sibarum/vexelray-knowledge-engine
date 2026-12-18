package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Alter;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Begin;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.Get;
import dev.vexelray.knowledge.wire.Got;
import dev.vexelray.knowledge.wire.IdBlock;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Inserted;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Planned;
import dev.vexelray.knowledge.wire.Query;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Register;
import dev.vexelray.knowledge.wire.Reparent;
import dev.vexelray.knowledge.wire.RowBytes;
import dev.vexelray.knowledge.wire.Scan;
import dev.vexelray.knowledge.wire.ScanIndex;
import dev.vexelray.knowledge.wire.ScanUnder;
import dev.vexelray.knowledge.wire.Settle;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.SpaceAt;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Stream;
import dev.vexelray.knowledge.wire.Streamed;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;
import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.knowledge.wire.WriteSpec;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.link.LinkState;
import dev.vexelray.runtime.link.Peer;
import dev.vexelray.runtime.link.PeerSender;
import sibarum.atchung.Sender;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The server's sessions (slice 5 plan §6.2, C-2): one per client linked to an accept end, holding its open
 * transactions and cursors, and answering each request to the client that asked alone. A session is its link: it
 * opens with the first request from a peer, and ends when the peer is lost or the end closes, abandoning what it held.
 *
 * <p>Requests for one session are handled in arrival order on this daemon's thread, so a {@code Txn} is touched by one
 * thread at a time. A commit does not hold the thread: its outcome is sent when its future completes, from the thread
 * that completes it, as a send from outside the daemon's round. A request that fails is answered with {@link Refused},
 * carrying the {@code EngineException}'s text; what comes off the link is not trusted, so a malformed one is refused
 * the same way.
 *
 * <p><b>Micro-commits</b> (C-10, C-12): a {@link Stream} is a whole write set, applied to a transaction at the
 * engine's snapshot now, or at its own, and committed by its key without holding the thread. A session has at most
 * {@link SessionLimits#streamInflight} without an outcome; one past it is refused, not waited for.
 *
 * <p>A micro-commit may carry a snapshot, a timestamp the shard has applied such as a changefeed's watermark, and is
 * then validated there ({@link Shard#beginApplied}). Changefeeds are not this daemon's but {@link Feeds}'.
 *
 * <p><b>Queries run on the job pool</b> (slice 5 plan G7, ruled 2026-12-17), not on this thread, so a long one holds
 * up no other session. The query and its transaction go to {@link QueryJob} in a {@link RunQuery}, on a {@code @Local}
 * topic, and the transaction is busy until the {@link QueryRan} comes back: any other request for it is refused, as a
 * client never sends one while it waits. One abandoned meanwhile, or whose session ends, is closed when the reply
 * comes. Scans stay on this thread, a page at a time.
 *
 * <p>Paced back to back: a client waits for each answer, so a frame between batches would be paid on every request
 * (30 Hz, about 33 ms, by the runtime's headless pacing).
 */
@Daemon(name = "sessions", frame = Daemon.BACK_TO_BACK)
public final class Sessions {

    /** How many requests may wait in a mailbox at once, from all sessions together. */
    static final int MAILBOX = 4096;

    /** What a session holds: its open transactions and cursors, by the numbers the client gave them. */
    private static final class Session {
        final Map<Long, Txn> txns = new HashMap<>();
        final Map<Long, Cursor> cursors = new HashMap<>();
        /** Transactions a query is running in, on the job pool: not this thread's until its reply. */
        final Set<Long> busy = new HashSet<>();
        /** Micro-commits sent and not ended: counted down from the threads that end them. */
        final AtomicInteger streaming = new AtomicInteger();
    }

    /** An open cursor: what is still to send, as pages. */
    private interface Cursor extends AutoCloseable {
        Page next(long id, long cursor, int rows);

        @Override
        void close();
    }

    private final Engine engine;
    private final Shard shard;
    private final PeerSender<Done> done;
    private final PeerSender<Began> began;
    private final PeerSender<Got> got;
    private final PeerSender<Inserted> inserted;
    private final PeerSender<Page> pages;
    private final PeerSender<Planned> planned;
    private final PeerSender<VectorFound> vectors;
    private final PeerSender<Ended> ended;
    private final PeerSender<Described> described;
    private final PeerSender<IdBlock> blocks;
    private final PeerSender<Refused> refused;
    private final PeerSender<Streamed> streamed;
    private final SessionLimits limits;
    private final Map<Peer, Session> sessions = new HashMap<>();
    private final Sender<RunQuery> queries;

    public Sessions(@Local Engine engine, @Local Shard shard, PeerSender<Done> done, PeerSender<Began> began,
                    PeerSender<Got> got, PeerSender<Inserted> inserted, PeerSender<Page> pages,
                    PeerSender<Planned> planned, PeerSender<VectorFound> vectors, PeerSender<Ended> ended,
                    PeerSender<Described> described, PeerSender<IdBlock> blocks, PeerSender<Refused> refused,
                    PeerSender<Streamed> streamed, @Local SessionLimits limits, Sender<RunQuery> queries) {
        this.queries = queries;
        this.engine = engine;
        this.shard = shard;
        this.done = done;
        this.began = began;
        this.got = got;
        this.inserted = inserted;
        this.pages = pages;
        this.planned = planned;
        this.vectors = vectors;
        this.ended = ended;
        this.described = described;
        this.blocks = blocks;
        this.refused = refused;
        this.streamed = streamed;
        this.limits = limits;
    }

    // ---- sessions ----

    private Session session(Peer peer) {
        return sessions.computeIfAbsent(peer, p -> new Session());
    }

    private Txn txn(Peer peer, long txn) {
        Session s = session(peer);
        Txn t = s.txns.get(txn);
        if (t == null) {
            throw new EngineException("no open transaction " + txn + " in this session");
        }
        if (s.busy.contains(txn)) {
            throw new EngineException("transaction " + txn + " is running a query: one request at a time");
        }
        return t;
    }

    /**
     * A session ends with its link: a peer lost, or the accept end closed. Its open transactions are abandoned, its
     * cursors closed.
     */
    @Subscribe(capacity = MAILBOX)
    public void link(LinkState state) {
        if (state.state().equals(LinkState.LOST) || state.state().equals(LinkState.CLOSED)) {
            sessions.entrySet().removeIf(e -> {
                if (!e.getKey().name().equals(state.runtime())) {
                    return false;
                }
                end(e.getValue());
                return true;
            });
        }
    }

    private static void end(Session s) {
        s.cursors.values().forEach(Cursor::close);
        s.busy.forEach(s.txns::remove);             // closed when their query's reply comes
        s.txns.values().forEach(t -> {
            try {
                t.close();
            } catch (RuntimeException ignored) {
                // abandoning what a lost client held: nothing to tell it
            }
        });
        s.cursors.clear();
        s.txns.clear();
    }

    /** Answers {@code id} with what {@code answer} gives, or with a refusal if it throws. */
    private <T> void answer(Peer peer, long id, PeerSender<T> to, Supplier<T> answer) {
        T reply;
        try {
            reply = answer.get();
        } catch (RuntimeException e) {
            refused.send(peer, Specs.refused(id, e));
            return;
        }
        to.send(peer, reply);
    }

    // ---- transactions ----

    @Subscribe(capacity = MAILBOX)
    public void begin(Begin b, Peer from) {
        answer(from, b.id(), began, () -> {
            Session s = session(from);
            if (s.txns.containsKey(b.txn())) {
                throw new EngineException("transaction " + b.txn() + " is already open in this session");
            }
            // Every session is untrusted until M6 (slice 5, C-12): what its client claims is not a privilege.
            if (b.trusted() || b.trustedSnapshot() != null) {
                throw new EngineException("a session holds no TRUSTED_CLOCK: it reads and commits at the server's"
                        + " timestamps");
            }
            if (b.priority()) {
                throw new EngineException("a session holds no COMMIT_PRIORITY");
            }
            Txn t = engine.begin(Specs.options(b));
            Timestamp floor = Specs.timestamp(b.floor());
            if (floor != null && t.snapshot().compareTo(floor) < 0) {
                t.close();
                throw new EngineException("the snapshot " + t.snapshot() + " is below the session's floor " + floor);
            }
            s.txns.put(b.txn(), t);
            return new Began(b.id(), Specs.stamp(t.snapshot()));
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void snapshot(Snapshot s, Peer from) {
        answer(from, s.id(), began, () -> new Began(s.id(), Specs.stamp(txn(from, s.txn()).snapshot())));
    }

    @Subscribe(capacity = MAILBOX)
    public void commit(Commit c, Peer from) {
        Txn t;
        try {
            t = txn(from, c.txn());
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(c.id(), e));
            return;
        }
        session(from).txns.remove(c.txn());
        try {
            t.commitAsync(Specs.options(c)).whenComplete((o, x) -> {
                if (x != null) {
                    Throwable cause = x instanceof java.util.concurrent.CompletionException && x.getCause() != null
                            ? x.getCause() : x;
                    refused.send(from, Specs.refused(c.id(), cause));
                } else {
                    ended.send(from, new Ended(c.id(), Specs.outcome(o)));
                }
            });
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(c.id(), e));
        }
    }

    /**
     * A commit resent after a lost link (C-6), by its key: the first outcome under it, or refused as not applied, which
     * the key is then decided as ({@link Shard#settle}). It needs no transaction, since its own went with the session
     * the link was.
     */
    @Subscribe(capacity = MAILBOX)
    public void settle(Settle s, Peer from) {
        try {
            shard.settle(s.key()).whenComplete((o, x) -> {
                if (x != null) {
                    Throwable cause = x instanceof java.util.concurrent.CompletionException && x.getCause() != null
                            ? x.getCause() : x;
                    refused.send(from, Specs.refused(s.id(), cause));
                } else if (o.isPresent()) {
                    ended.send(from, new Ended(s.id(), Specs.outcome(o.get())));
                } else {
                    refused.send(from, new Refused(s.id(), Specs.NOT_APPLIED,
                            "the commit was not applied: its link was lost before it was decided, and now it never"
                                    + " will be"));
                }
            });
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(s.id(), e));
        }
    }

    /**
     * A micro-commit (C-10): its writes applied to a transaction at the engine's snapshot now, or at the snapshot it
     * carries if the shard has applied it ({@link Shard#beginApplied}), each a write of its whole row or a delete, and
     * committed by its key, its outcome sent when it ends. One past the session's limit in flight is refused (C-12).
     * The key is the client's, so a resend after a lost link is answered with the first outcome.
     */
    @Subscribe(capacity = MAILBOX)
    public void stream(Stream s, Peer from) {
        Session session = session(from);
        Txn t = null;
        try {
            if (s.key().length == 0) {
                throw new EngineException("a micro-commit without an idempotency key");
            }
            if (s.writes().isEmpty()) {
                throw new EngineException("a micro-commit of no writes");
            }
            if (session.streaming.get() >= limits.streamInflight()) {
                throw new EngineException("more than " + limits.streamInflight()
                        + " micro-commits in flight in this session (knowledge.stream.inflight)");
            }
            Timestamp at = Specs.timestamp(s.snapshot());
            t = at == null ? engine.begin(TxnOptions.snapshot()) : shard.beginApplied(at);
            for (WriteSpec w : s.writes()) {
                if (w.row() == null) {
                    t.delete(w.table(), Specs.id(w.rowId()));
                } else {
                    t.update(w.table(), idOf(w.table(), w.rowId()), row(w.table(), w.row()));
                }
            }
            Txn committing = t;
            t = null;
            session.streaming.incrementAndGet();
            committing.commitAsync(CommitOptions.idempotencyKey(s.key())).whenComplete((o, x) -> {
                session.streaming.decrementAndGet();
                if (x != null) {
                    Throwable cause = x instanceof java.util.concurrent.CompletionException && x.getCause() != null
                            ? x.getCause() : x;
                    refused.send(from, Specs.refused(s.id(), cause));
                } else {
                    streamed.send(from, new Streamed(s.id(), s.key(), Specs.outcome(o)));
                }
            });
        } catch (RuntimeException e) {
            if (t != null) {
                t.close();
            }
            refused.send(from, Specs.refused(s.id(), e));
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void abandon(Abandon a, Peer from) {
        answer(from, a.id(), done, () -> {
            Session s = session(from);
            Txn t = s.txns.remove(a.txn());
            if (t != null && !s.busy.contains(a.txn())) {
                t.close();                          // a busy one is closed when its query's reply comes
            }
            return new Done(a.id());
        });
    }

    // ---- reads and writes ----

    private List<ColumnType> types(String table) {
        return engine.table(table).map(TableDef::types)
                .orElseThrow(() -> new EngineException("table " + table + " does not exist"));
    }

    private List<ColumnType> typesOf(Id id) {
        return shard.tableOf(id.classifier()).map(TableDef::types)
                .orElseThrow(() -> new EngineException("no table has classifier " + id.classifier()));
    }

    /** The row of the request, checked against the table's types before it is decoded. */
    private Row row(String table, RowBytes row) {
        List<ColumnType> want = types(table);
        if (!want.equals(Specs.types(row.types()))) {
            throw new EngineException("a row of " + table + " has the types " + Specs.types(row.types())
                    + ", not " + want);
        }
        return Specs.row(row);
    }

    @Subscribe(capacity = MAILBOX)
    public void get(Get g, Peer from) {
        answer(from, g.id(), got, () -> new Got(g.id(), txn(from, g.txn()).get(g.table(), Specs.id(g.rowId()))
                .map(r -> Specs.row(types(g.table()), r)).orElse(null)));
    }

    @Subscribe(capacity = MAILBOX)
    public void insert(Insert i, Peer from) {
        answer(from, i.id(), inserted, () -> {
            Txn t = txn(from, i.txn());
            Row row = row(i.table(), i.row());
            if (i.rowId() == null) {
                return new Inserted(i.id(), Specs.id(t.insert(i.table(), row)));
            }
            t.update(i.table(), idOf(i.table(), i.rowId()), row);
            return new Inserted(i.id(), i.rowId());
        });
    }

    /**
     * The ID {@code rowId} names, which must be one of {@code table}'s, or for an extension's table its base's: so a
     * client cannot write a row of one table under another's ID.
     */
    private Id idOf(String table, byte[] rowId) {
        Id id = Specs.id(rowId);
        TableDef t = engine.table(table).orElseThrow(() -> new EngineException("table " + table + " does not exist"));
        String owner = t.extensionOf() != null ? t.extensionOf() : t.name();
        if (!shard.tableOf(id.classifier()).map(TableDef::name).equals(Optional.of(owner))) {
            throw new EngineException(id + " is not an ID of " + owner);
        }
        return id;
    }

    @Subscribe(capacity = MAILBOX)
    public void update(Update u, Peer from) {
        answer(from, u.id(), done, () -> {
            txn(from, u.txn()).update(u.table(), Specs.id(u.rowId()), row(u.table(), u.row()));
            return new Done(u.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void delete(Delete d, Peer from) {
        answer(from, d.id(), done, () -> {
            txn(from, d.txn()).delete(d.table(), Specs.id(d.rowId()));
            return new Done(d.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void reparent(Reparent r, Peer from) {
        answer(from, r.id(), done, () -> {
            txn(from, r.txn()).reparent(Ref.of(Specs.id(r.rowId())), Ref.of(Specs.id(r.parent())));
            return new Done(r.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void embed(Embed e, Peer from) {
        answer(from, e.id(), done, () -> {
            txn(from, e.txn()).embed(e.table(), Specs.id(e.rowId()), e.key(), Specs.vec(e.vec()), e.instruction());
            return new Done(e.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void unembed(Unembed u, Peer from) {
        answer(from, u.id(), done, () -> {
            txn(from, u.txn()).unembed(u.table(), Specs.id(u.rowId()), u.key());
            return new Done(u.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void vector(Vector v, Peer from) {
        answer(from, v.id(), vectors, () -> Specs.vectorFound(v.id(),
                txn(from, v.txn()).vector(v.table(), Specs.id(v.rowId()), v.key())));
    }

    @Subscribe(capacity = MAILBOX)
    public void spaceAt(SpaceAt s, Peer from) {
        answer(from, s.id(), described, () -> new Described(s.id(), null, null,
                Specs.space(txn(from, s.txn()).embedding(s.name()).orElse(null))));
    }

    // ---- cursors ----

    /** A scan's rows, read ahead by one so its last page says it is the last. */
    private static final class RowsCursor implements Cursor {
        private final RowCursor rows;
        private final List<ColumnType> types;
        private boolean ahead;

        RowsCursor(RowCursor rows, List<ColumnType> types) {
            this.rows = rows;
            this.types = types;
            this.ahead = rows.next();
        }

        @Override
        public Page next(long id, long cursor, int max) {
            Wire.PageFill fill = new Wire.PageFill(max);
            List<RowBytes> out = new ArrayList<>();
            List<byte[]> ids = new ArrayList<>();
            while (ahead && !fill.full()) {
                RowBytes row = Specs.row(types, rows.row());
                byte[] rowId = Specs.id(rows.id());
                out.add(row);
                ids.add(rowId);
                fill.add(row, rowId);
                ahead = rows.next();
            }
            return new Page(id, cursor, out, ids, !ahead, List.of(), null, List.of(), List.of(), null);
        }

        @Override
        public void close() {
            rows.close();
        }
    }

    /** A query's result, paged as it was asked for. */
    private static final class ResultCursor implements Cursor {
        private final ArrayDeque<Page> pages;

        ResultCursor(List<Page> pages) {
            this.pages = new ArrayDeque<>(pages);
        }

        @Override
        public Page next(long id, long cursor, int max) {
            Page p = pages.removeFirst();
            return new Page(id, cursor, p.rows(), p.ids(), p.last(), p.columns(), p.types(), p.fetchedIds(),
                    p.fetchedRows(), p.audit());
        }

        @Override
        public void close() {
            pages.clear();
        }
    }

    /** Opens {@code cursor} in the session, and answers with its first page; one that is also its last closes it. */
    private Page open(Peer from, long id, long cursor, int max, Supplier<Cursor> make) {
        Session s = session(from);
        if (s.cursors.containsKey(cursor)) {
            throw new EngineException("cursor " + cursor + " is already open in this session");
        }
        Cursor c = make.get();
        return page(s, c, id, cursor, max);
    }

    private static Page page(Session s, Cursor c, long id, long cursor, int max) {
        Page p = c.next(id, cursor, max);
        if (p.last()) {
            c.close();
            s.cursors.remove(cursor);
        } else {
            s.cursors.put(cursor, c);
        }
        return p;
    }

    @Subscribe(capacity = MAILBOX)
    public void scan(Scan sc, Peer from) {
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(),
                () -> new RowsCursor(txn(from, sc.txn()).scan(sc.table()), types(sc.table()))));
    }

    @Subscribe(capacity = MAILBOX)
    public void scanIndex(ScanIndex sc, Peer from) {
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(), () -> {
            TableDef table = shard.tableOfIndex(sc.index())
                    .orElseThrow(() -> new EngineException("no index " + sc.index()));
            return new RowsCursor(txn(from, sc.txn()).scanIndex(sc.index(), Specs.range(sc.range())), table.types());
        }));
    }

    @Subscribe(capacity = MAILBOX)
    public void scanUnder(ScanUnder sc, Peer from) {
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(),
                () -> new RowsCursor(txn(from, sc.txn()).scanUnder(sc.table(), Specs.id(sc.ancestor())),
                        types(sc.table()))));
    }

    /** Hands the query to the job pool, with its transaction, which is busy until the reply ({@link #ran}). */
    @Subscribe(capacity = MAILBOX)
    public void query(Query q, Peer from) {
        RunQuery run;
        try {
            Session s = session(from);
            if (s.cursors.containsKey(q.cursor())) {
                throw new EngineException("cursor " + q.cursor() + " is already open in this session");
            }
            run = new RunQuery(from, q.id(), q.txn(), q.cursor(), q.page(), txn(from, q.txn()), Specs.ir(q.ir()));
            s.busy.add(q.txn());
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(q.id(), e));
            return;
        }
        queries.send(run);
    }

    /**
     * A query's reply from the job pool: its transaction is the session's again, and the client is answered with the
     * first page. One whose session ended, or whose transaction was abandoned, meanwhile is closed, and nobody told.
     */
    @Subscribe(capacity = MAILBOX)
    public void ran(QueryRan r) {
        Session s = sessions.get(r.peer());
        boolean kept = s != null && s.busy.remove(r.txn()) && s.txns.get(r.txn()) == r.handle();
        if (!kept) {
            try {
                r.handle().close();
            } catch (RuntimeException ignored) {
                // abandoned: nothing to tell
            }
            return;
        }
        if (r.refused() != null) {
            refused.send(r.peer(), r.refused());
            return;
        }
        answer(r.peer(), r.id(), pages, () -> open(r.peer(), r.id(), r.cursor(), r.page(),
                () -> new ResultCursor(Specs.pages(r.id(), r.cursor(), r.result(), r.page(), this::typesOf))));
    }

    @Subscribe(capacity = MAILBOX)
    public void nextPage(NextPage n, Peer from) {
        answer(from, n.id(), pages, () -> {
            Session s = session(from);
            Cursor c = s.cursors.get(n.cursor());
            if (c == null) {
                throw new EngineException("no open cursor " + n.cursor() + " in this session");
            }
            return page(s, c, n.id(), n.cursor(), n.page());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void closeCursor(CloseCursor c, Peer from) {
        answer(from, c.id(), done, () -> {
            Cursor open = session(from).cursors.remove(c.cursor());
            if (open != null) {
                open.close();
            }
            return new Done(c.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void explain(Explain e, Peer from) {
        answer(from, e.id(), planned, () -> new Planned(e.id(),
                Specs.plan(txn(from, e.txn()).explain(Specs.ir(e.ir())))));
    }

    // ---- the schema ----

    @Subscribe(capacity = MAILBOX)
    public void alter(Alter a, Peer from) {
        answer(from, a.id(), ended, () -> new Ended(a.id(), Specs.outcome(engine.ddl(Specs.ddl(a)))));
    }

    @Subscribe(capacity = MAILBOX)
    public void register(Register r, Peer from) {
        answer(from, r.id(), ended, () -> {
            Outcome o = engine.register(Specs.definitions(r));
            return new Ended(r.id(), Specs.outcome(o));
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void describe(Describe d, Peer from) {
        answer(from, d.id(), described, () -> switch (d.kind()) {
            case "table" -> new Described(d.id(), Specs.table(engine.table(d.name()).orElse(null)), null, null);
            case "graph" -> new Described(d.id(), null, Specs.graph(engine.graph(d.name()).orElse(null)), null);
            case "embedding" -> new Described(d.id(), null, null,
                    Specs.space(engine.embedding(d.name()).orElse(null)));
            case "classifier" -> new Described(d.id(), Specs.table(shard.tableOf(classifier(d.name())).orElse(null)),
                    null, null);
            case "index" -> new Described(d.id(), Specs.table(shard.tableOfIndex(d.name()).orElse(null)), null,
                    null);
            default -> throw new EngineException("no definition is of kind " + d.kind());
        });
    }

    private static int classifier(String name) {
        try {
            return Integer.parseInt(name);
        } catch (NumberFormatException e) {
            throw new EngineException("a classifier is a number, not " + name);
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void ids(Ids i, Peer from) {
        answer(from, i.id(), blocks, () -> new IdBlock(i.id(), i.table(), Specs.ids(shard.ids(i.table(), i.count()))));
    }
}
