package dev.vexelray.knowledge.runtime;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.auth.ScramServer;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.shard.ShardVerifiers;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.txn.CoverageWait;
import dev.vexelray.knowledge.txn.Shard;
import dev.vexelray.knowledge.wire.Challenge;
import dev.vexelray.knowledge.wire.GrantSpec;
import dev.vexelray.knowledge.wire.Inspect;
import dev.vexelray.knowledge.wire.Inspected;
import dev.vexelray.knowledge.wire.ReadAudit;
import dev.vexelray.knowledge.wire.Audited;
import dev.vexelray.knowledge.wire.PolicySpec;
import dev.vexelray.knowledge.wire.RoleSpec;
import dev.vexelray.knowledge.wire.Secure;
import dev.vexelray.knowledge.wire.SecuritySpecs;
import dev.vexelray.knowledge.wire.TokenSpec;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Priorities;
import dev.vexelray.knowledge.wire.PriorityList;
import dev.vexelray.knowledge.wire.AskReplicas;
import dev.vexelray.knowledge.wire.ReplicaList;
import dev.vexelray.knowledge.wire.ReplicaSpec;
import dev.vexelray.knowledge.wire.Proof;
import dev.vexelray.knowledge.wire.Welcome;
import dev.vexelray.runtime.core.Timer;
import dev.vexelray.runtime.core.Timer.Scheduled;
import dev.vexelray.runtime.link.Listening;
import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Alter;
import dev.vexelray.knowledge.wire.AskCoverage;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Begin;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.CoverageFound;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.EndPriority;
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
import dev.vexelray.knowledge.wire.TakeWork;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;
import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.knowledge.wire.WorkList;
import dev.vexelray.knowledge.wire.WriteSpec;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Started;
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
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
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
 * <p><b>A priority transaction's begin and writes run there too</b> (slice 6 plan §6.8), since each may wait for the
 * sequencer to grant a claim: {@link PriorityJob}, one at a time for a transaction. A client sends inserts without
 * waiting for their answers, so a request that comes for the transaction meanwhile is not refused but held, and
 * handled in its turn. A transaction whose session ends meanwhile is closed, and its claims go, when the job is done.
 *
 * <p><b>A wait for an embedding version's coverage holds no thread</b> (slice 6 plan P-13), neither this one nor one of
 * the job pool: the request is kept in its session, and a {@link CoverageDue} says when it may go on. A transaction that
 * asks for a coverage waits so before it begins, and a schema change before it makes an asynchronous version active.
 *
 * <p><b>Embedding work is handed out on the job pool</b> ({@link TakeJob}).
 *
 * <p>Paced back to back: a client waits for each answer, so a frame between batches would be paid on every request
 * (30 Hz, about 33 ms, by the runtime's headless pacing).
 */
@Daemon(name = "sessions", frame = Daemon.BACK_TO_BACK)
public final class Sessions {

    /** How many requests may wait in a mailbox at once, from all sessions together. */
    static final int MAILBOX = 4096;

    /** A request held until its transaction is this thread's again. */
    private record Held(long id, Runnable request) {
    }

    /**
     * A request that waits for an embedding version's coverage (slice 6 plan P-13): the transaction it begins, or -1;
     * its wait; and what is done once that is over, given {@code ""} or why it was not met.
     */
    private record Covering(long txn, CoverageWait until, Scheduled late, Consumer<String> then) {
    }

    /** Where a session is in logging in (M6 plan §6.3): only {@code Hello} is heard until it is {@code IN}. */
    private enum State { NEW, CHALLENGED, IN, ENDED }

    /** What a session holds: its open transactions and cursors, by the numbers the client gave them. */
    private static final class Session {
        State state = State.NEW;
        /** The exchange under way, while {@code CHALLENGED}. */
        ScramServer exchange;
        /** The name it logs in by, a role's or a token's id: what the throttle counts. */
        String name;
        /** Who it logged in as, once {@code IN}. */
        Logins.Login login;
        /** The answer to its proof, held until the throttle lets it go. */
        Runnable proven;
        /** Why it ended, once {@code ENDED}. */
        String ended;
        /** Requests heard before it logged in, run in order once it has, and never if it does not. */
        final ArrayDeque<Runnable> waiting = new ArrayDeque<>();
        final Map<Long, Txn> txns = new HashMap<>();
        final Map<Long, Cursor> cursors = new HashMap<>();
        /** Transactions a query is running in, on the job pool: not this thread's until its reply. */
        final Set<Long> busy = new HashSet<>();
        /** Its priority transactions, open or beginning. */
        final Set<Long> priority = new HashSet<>();
        /** Those of them with a call on the job pool, not this thread's until its reply, and that call. */
        final Map<Long, PriorityWork> working = new HashMap<>();
        /** Requests heard for one of those meanwhile, in order. */
        final Map<Long, ArrayDeque<Held>> held = new HashMap<>();
        /** Requests that wait for an embedding version's coverage, by their numbers. */
        final Map<Long, Covering> covering = new HashMap<>();
        /**
         * The micro-commits in flight by key, each with the ids of the copies heard since, which get its answer. Taken
         * out from the threads that end them.
         */
        final Map<java.nio.ByteBuffer, List<Long>> streaming = new java.util.concurrent.ConcurrentHashMap<>();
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
    private final PeerSender<Inspected> inspected;
    private final PeerSender<Audited> audited;
    private final PeerSender<PriorityList> priorities;
    private final PeerSender<ReplicaList> replicas;
    private final Sender<RunPriority> priority;
    private final Sender<RunTake> takes;
    private final PeerSender<WorkList> works;
    private final PeerSender<CoverageFound> coverages;
    private final PeerSender<IdBlock> blocks;
    private final PeerSender<Refused> refused;
    private final PeerSender<Streamed> streamed;
    private final SessionLimits limits;
    private final Map<Peer, Session> sessions = new HashMap<>();
    private final Sender<RunQuery> queries;
    private final PeerSender<Challenge> challenges;
    private final PeerSender<Welcome> welcomes;
    private final Logins logins;
    private final ShardVerifiers verifiers;
    private final SecretEntropy entropy;
    private final Auth auth;
    private final Timer timer;
    private final Sender<Wake> wakes;
    private final Throttle throttle = new Throttle();
    /** Where each accept end listens: an in-VM one lets the owner in without credentials (A-12). */
    private final Map<String, String> ends = new HashMap<>();

    public Sessions(@Local Engine engine, @Local Shard shard, PeerSender<Done> done, PeerSender<Began> began,
                    PeerSender<Got> got, PeerSender<Inserted> inserted, PeerSender<Page> pages,
                    PeerSender<Planned> planned, PeerSender<VectorFound> vectors, PeerSender<Ended> ended,
                    PeerSender<Described> described, PeerSender<Inspected> inspected, PeerSender<IdBlock> blocks, PeerSender<Refused> refused,
                    PeerSender<Streamed> streamed, @Local SessionLimits limits, Sender<RunQuery> queries,
                    PeerSender<Challenge> challenges, PeerSender<Welcome> welcomes, @Local Logins logins,
                    @Local ShardVerifiers verifiers, @Local SecretEntropy entropy, @Local Auth auth,
                    @Local Timer timer, Sender<Wake> wakes, PeerSender<Audited> audited,
                    PeerSender<PriorityList> priorities, Sender<RunPriority> priority, Sender<RunTake> takes,
                    PeerSender<WorkList> works, PeerSender<CoverageFound> coverages,
                    PeerSender<ReplicaList> replicas) {
        this.replicas = replicas;
        this.takes = takes;
        this.works = works;
        this.coverages = coverages;
        this.priorities = priorities;
        this.priority = priority;
        this.audited = audited;
        this.wakes = wakes;
        this.queries = queries;
        this.challenges = challenges;
        this.welcomes = welcomes;
        this.logins = logins;
        this.verifiers = verifiers;
        this.entropy = entropy;
        this.auth = auth;
        this.timer = timer;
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
        this.inspected = inspected;
        this.blocks = blocks;
        this.refused = refused;
        this.streamed = streamed;
        this.limits = limits;
    }

    // ---- sessions ----

    /** The session of {@code peer}, whatever its state: made on its first request. */
    private Session opened(Peer peer) {
        return sessions.computeIfAbsent(peer, p -> {
            Session s = new Session();
            if (p.end().equals(Replicator.PEERS)) {
                // Every end carries every message, so what comes by the replicas' own is refused here (slice 7, N-14).
                s.state = State.ENDED;
                s.ended = "the end " + p.end() + " is for replicas; clients connect to the one named clients";
            }
            return s;
        });
    }

    /**
     * The session of {@code peer}, which must have logged in and may still go on (A-8, A-15): its role may still log
     * in and is unlocked, and its token, if it logged in by one, is neither revoked nor expired. One that may not is
     * ended here, abandoning what it held, and refuses every request after.
     *
     * @throws EngineException if it has not logged in, or has ended
     */
    private Session session(Peer peer) {
        Session s = opened(peer);
        switch (s.state) {
            case IN -> {
                Logins.Login l = s.login;
                if (!l.role().equals(Role.OWNER) && !verifiers.live(l.role(), l.token())) {
                    end(s);
                    s.state = State.ENDED;
                    s.ended = "the session ended: its role was dropped or locked, or its token revoked or expired";
                    logins.remove(peer);
                    throw new EngineException(s.ended);
                }
                return s;
            }
            case ENDED -> throw new EngineException(s.ended);
            default -> throw new EngineException("not logged in: a session logs in (Hello) before anything else");
        }
    }

    /** The shard as the role {@code peer} logged in as. */
    private ShardEngine engine(Peer peer) {
        return session(peer).login.engine();
    }

    /** {@code table} if {@code peer}'s role sees it, else nothing (A-20). */
    private Optional<TableDef> seen(Peer peer, Optional<TableDef> table) {
        return table.filter(t -> engine(peer).table(t.name()).isPresent());
    }

    // ---- logging in (M6 plan A-8) ----

    private boolean initDone;

    /**
     * Has the first admin made from {@code knowledge.auth.init.file}, if given (A-11), as soon as the shard's daemons
     * run: not in this hook, since it commits, and the shard's daemons commit only once every daemon has started. A
     * {@code Hello} heard first makes it then.
     */
    @Started
    public void started() {
        SessionsStarter.mayListen(shard, auth);
        if (!auth.initFile().isEmpty() || !shard.leads()) {
            timer.after(java.time.Duration.ofMillis(1), AdminDue.TOPIC, new AdminDue(0));
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void adminDue(AdminDue d) {
        initAdmin();
        if (!initDone) {
            timer.after(java.time.Duration.ofMillis(500), AdminDue.TOPIC, d);
        }
    }

    private void initAdmin() {
        if (initDone) {
            return;
        }
        java.nio.file.Path file = auth.initFile().isEmpty() ? null : java.nio.file.Path.of(auth.initFile());
        if (!shard.leads()) {
            // Another replica makes it, or this one once it leads. The password is not left lying about meanwhile.
            if (file != null && java.nio.file.Files.exists(file) && SessionsStarter.knowsAdmin(shard)) {
                SessionsStarter.consume(file, auth.consume());
            }
            return;
        }
        try {
            if (file != null && (java.nio.file.Files.exists(file) || !SessionsStarter.knowsAdmin(shard))) {
                SessionsStarter.initAdmin(shard, file, entropy, auth.iterations(), auth.consume());
            } else {
                String nobody = SessionsStarter.nobodyMayLogIn(shard, auth);
                if (nobody != null) {
                    LOG.error(nobody);
                }
            }
            initDone = true;
        } catch (NotLeader e) {
            // It lost the lead meanwhile. The next leader, or this one again, sees to it.
        }
    }

    /** Where an accept end listens: an in-VM end ({@code local:}) lets the owner log in without credentials. */
    @Subscribe(capacity = MAILBOX)
    public void listening(Listening l) {
        ends.put(l.end(), l.address());
    }

    /** What a client is told by a replica that follows (slice 7): who may log in is only read where the lead is. */
    static final String NOT_LEADING = "this replica does not lead the shard; connect to the one that does";

    private static final sibarum.probe.Log LOG = sibarum.probe.Log.of("knowledge.sessions");

    /** What every failed login is answered with, whatever failed (A-19). */
    static final String FAILED = "authentication failed";

    private void refuseLogin(Peer from, Session s, long id) {
        refuseLogin(from, s, id, FAILED);
    }

    /** The mechanism a session's login began with, from its {@code mechanism:name}. */
    private static String mechanism(Session s) {
        return s.name.substring(0, Math.max(0, s.name.indexOf(':')));
    }

    /**
     * Ends the session for {@code why}, {@link #FAILED} for any failed proof, so it tells a guesser nothing; and closes
     * its link once the refusal is written (A-8, G4). The session is forgotten when the link's end is heard.
     */
    private void refuseLogin(Peer from, Session s, long id, String why) {
        if (shard.leads()) {                    // a replica that follows writes nothing, and would keep it for ever
            String claimed = s.name == null ? "" : s.name.substring(s.name.indexOf(':') + 1);
            shard.audit().record(claimed.isEmpty() ? "?" : claimed, null,
                    dev.vexelray.knowledge.api.security.SecurityEvent.LOGIN_REFUSED,
                    (s.name == null ? "" : mechanism(s) + ": ") + why);
        }
        s.state = State.ENDED;
        s.waiting.clear();
        s.exchange = null;
        s.ended = "the session ended: " + why;
        refused.send(from, new Refused(id, Specs.REFUSED, why, null));
        refused.close(from);
    }

    /**
     * Why {@code role} may not open one more session, or null: it has its {@code sessions.max} open, the tightest of
     * its own and its roles' (A-18). Said only once its proof has passed, so it tells a guesser nothing.
     */
    private String full(String role) {
        if (role.equals(Role.OWNER)) {
            return null;
        }
        int max = shard.access(role).sessionsMax();
        return max > 0 && logins.count(role) >= max
                ? "role " + role + " has " + max + " sessions open, its most (sessions.max)" : null;
    }

    /** The most micro-commits in flight a session may have: its role's, or the engine's default (A-18). */
    private int streamInflight(Session s) {
        String role = s.login == null ? Role.OWNER : s.login.role();
        int own = role.equals(Role.OWNER) ? 0 : shard.access(role).streamInflight();
        return own > 0 ? own : limits.streamInflight();
    }

    /**
     * A session's first request: the owner over an in-VM end is let in at once (A-12); a password or token gets SCRAM's
     * challenge. Anything malformed, or a second {@code Hello}, ends the session.
     */
    @Subscribe(capacity = MAILBOX)
    public void hello(Hello h, Peer from) {
        initAdmin();
        Session s = opened(from);
        if (s.state != State.NEW) {
            if (s.state == State.IN || s.state == State.CHALLENGED) {
                end(s);
                logins.remove(from);
            }
            refuseLogin(from, s, h.id());
            return;
        }
        if (!shard.leads()) {
            refuseLogin(from, s, h.id(), NOT_LEADING);
            return;
        }
        if (h.mechanism().equals(OWNER)) {
            String at = ends.get(from.end());
            if (at == null || !at.startsWith("local:")) {
                refuseLogin(from, s, h.id());
                return;
            }
            in(from, s, new Logins.Login(Role.OWNER, null, base().as(Role.OWNER)), OWNER);
            welcomes.send(from, new Welcome(h.id(), Role.OWNER, ""));
            drain(s);
            return;
        }
        try {
            s.exchange = ScramServer.start(h.mechanism(), h.first(), verifiers, entropy, auth.iterations());
        } catch (RuntimeException e) {
            refuseLogin(from, s, h.id());
            return;
        }
        s.name = h.mechanism() + ":" + nameIn(h.first());
        s.state = State.CHALLENGED;
        challenges.send(from, new Challenge(h.id(), s.exchange.serverFirst()));
    }

    /** The name a {@code client-first-message} logs in by, for the throttle. */
    private static String nameIn(String first) {
        int n = first.indexOf("n=", 3);
        int comma = n < 0 ? -1 : first.indexOf(',', n);
        return n < 0 || comma < 0 ? "" : first.substring(n + 2, comma);
    }

    /**
     * The client's proof. Its answer, a welcome or a refusal, is sent at once, or once the throttle lets it go if this
     * name failed lately (A-19), so a guesser gets no faster answer for a wrong guess than for a right one.
     */
    @Subscribe(capacity = MAILBOX)
    public void proof(Proof p, Peer from) {
        Session s = opened(from);
        if (s.state != State.CHALLENGED || s.proven != null) {
            if (s.state == State.IN) {
                end(s);
                logins.remove(from);
            }
            refuseLogin(from, s, p.id());
            return;
        }
        Optional<ScramServer.Success> ok = s.exchange.finish(p.last());
        s.exchange = null;
        long now = System.nanoTime();
        long due = throttle.due(s.name, now);
        if (ok.isPresent()) {
            throttle.succeeded(s.name);
            ScramServer.Success yes = ok.get();
            s.proven = () -> {
                String full = full(yes.role());
                if (full != null) {
                    refuseLogin(from, s, p.id(), full);
                    return;
                }
                in(from, s, new Logins.Login(yes.role(), yes.token(), base().as(yes.role())), mechanism(s));
                welcomes.send(from, new Welcome(p.id(), yes.role(), yes.serverFinal()));
                drain(s);
            };
        } else {
            throttle.failed(s.name, due);
            s.proven = () -> refuseLogin(from, s, p.id());
        }
        if (due <= now) {
            release(s);
        } else {
            timer.after(java.time.Duration.ofNanos(due - now), LoginDue.TOPIC, new LoginDue(from));
        }
    }

    /** A throttled answer may go now. */
    @Subscribe(capacity = MAILBOX)
    public void loginDue(LoginDue d) {
        Session s = sessions.get(d.peer());
        if (s != null) {
            release(s);
        }
    }

    private static void release(Session s) {
        Runnable r = s.proven;
        s.proven = null;
        if (r != null && s.state == State.CHALLENGED) {
            r.run();
        }
    }

    private void in(Peer from, Session s, Logins.Login login, String mechanism) {
        shard.audit().record(login.role(), null, dev.vexelray.knowledge.api.security.SecurityEvent.LOGIN, mechanism);
        s.login = login;
        s.state = State.IN;
        logins.put(from, login);
        wakes.send(Feeds.FEEDS);            // what its feeds waited for may run now
    }

    /**
     * Whether {@code from} has not logged in yet, in which case {@code request} waits for it to (A-8: nothing runs
     * before a login). A connect end holds what its client sends while the link is down, and sends it when the link
     * is back, before the new session's {@code Hello}; so a session hears requests first, which run once it has
     * logged in. One that ended refuses them, through the handler.
     */
    private boolean later(Peer from, Runnable request) {
        Session s = opened(from);
        if (s.state != State.NEW && s.state != State.CHALLENGED) {
            return false;
        }
        if (s.waiting.size() >= MAILBOX) {
            refuseLogin(from, s, -1);
            s.waiting.clear();
            return true;
        }
        s.waiting.add(request);
        return true;
    }

    /**
     * Whether {@code request}, for transaction {@code txn}, waits: for a login, or for the transaction's call on the job
     * pool, after which it is handled in the order heard.
     */
    private boolean later(Peer from, long id, long txn, Runnable request) {
        if (later(from, request)) {
            return true;
        }
        Session s = sessions.get(from);
        if (!s.working.containsKey(txn)) {
            return false;
        }
        ArrayDeque<Held> held = s.held.computeIfAbsent(txn, t -> new ArrayDeque<>());
        if (held.size() >= MAILBOX) {
            refused.send(from, new Refused(id, Specs.REFUSED, "more than " + MAILBOX + " requests wait for transaction "
                    + txn, null));
        } else {
            held.add(new Held(id, request));
        }
        return true;
    }

    /** Runs what waited for {@code s} to log in, in the order heard. */
    private static void drain(Session s) {
        while (!s.waiting.isEmpty()) {
            s.waiting.removeFirst().run();
        }
    }

    /** The shard as its owner: what a login's view is made from. */
    private ShardEngine base() {
        return (ShardEngine) engine;
    }

    /** The mechanism by which the owner logs in over an in-VM end, without credentials (A-12). */
    public static final String OWNER = "OWNER";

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
            logins.removeLink(state.runtime());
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
        s.covering.values().forEach(Sessions::giveUp);
        s.covering.clear();
        s.cursors.values().forEach(Cursor::close);
        s.busy.forEach(s.txns::remove);             // closed when their query's reply comes
        s.working.keySet().forEach(s.txns::remove); // and these when their call's does
        s.working.clear();
        s.held.clear();
        s.priority.clear();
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
        if (later(from, b.id(), b.txn(), () -> begin(b, from))) {
            return;
        }
        if (b.covering() != null) {
            beginCovering(b, from);
            return;
        }
        if (b.priority()) {
            beginPriority(b, from);
            return;
        }
        answer(from, b.id(), began, () -> {
            Session s = session(from);
            free(s, b.txn());
            Txn t = begin(engine(from), b);
            s.txns.put(b.txn(), t);
            return new Began(b.id(), Specs.stamp(t.snapshot()));
        });
    }

    /**
     * The transaction {@code b} asks for. What it asks is checked against its role's privileges where it begins (A-13):
     * {@code TRUSTED_CLOCK} for a trusted one, {@code COMMIT_PRIORITY} for a priority one.
     */
    private static Txn begin(ShardEngine as, Begin b) {
        Txn t = as.begin(Specs.options(b));
        Timestamp floor = Specs.timestamp(b.floor());
        if (floor != null && t.snapshot().compareTo(floor) < 0) {
            t.close();
            throw new EngineException("the snapshot " + t.snapshot() + " is below the session's floor " + floor);
        }
        return t;
    }

    private static void free(Session s, long txn) {
        if (s.txns.containsKey(txn) || s.covering.values().stream().anyMatch(c -> c.txn() == txn)) {
            throw new EngineException("transaction " + txn + " is already open in this session");
        }
    }

    /** Begins {@code b} once the version it names is covered to now: the snapshot is taken after, as in process. */
    private void beginCovering(Begin b, Peer from) {
        Begin after = new Begin(b.id(), b.within(), b.txn(), b.isolation(), b.floor(), b.trustedSnapshot(), b.trusted(),
                b.priority(), b.claims(), null);
        CoverageWait wait;
        try {
            Session s = session(from);
            free(s, b.txn());
            wait = shard.covering(Specs.options(b), engine(from).role());
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(b.id(), e));
            return;
        }
        await(from, b.id(), b.txn(), b.within(), wait, why -> {
            if (why.isEmpty()) {
                begin(after, from);
            } else {
                refused.send(from, Specs.refused(b.id(), new EngineException(why)));
            }
        });
    }

    /**
     * Does {@code then} once {@code wait} is over: now if it is {@code null}, or else when a {@link CoverageDue} says so. It is
     * given up on after the engine's wait limit, or a little before the client's own ends, so that the client hears why.
     */
    private void await(Peer from, long id, long txn, long within, CoverageWait wait, Consumer<String> then) {
        if (wait == null) {
            then.accept("");
            return;
        }
        long most = Math.max(1, Math.min(shard.settings().waitMillis(), within - within / 10));
        CoverageDue due = new CoverageDue(from, id);
        session(from).covering.put(id, new Covering(txn, wait,
                timer.after(java.time.Duration.ofMillis(most), CoverageDue.TOPIC, due), then));
        wait.whenOver(() -> timer.after(java.time.Duration.ofNanos(1), CoverageDue.TOPIC, due));
    }

    /** A wait for a coverage is over, or has lasted as long as it may. */
    @Subscribe(capacity = MAILBOX)
    public void coverageDue(CoverageDue d) {
        Session s = sessions.get(d.peer());
        Covering c = s == null ? null : s.covering.remove(d.id());
        if (c != null) {
            c.late().cancel();
            c.then().accept(c.until().end());
        }
    }

    private static void giveUp(Covering c) {
        c.late().cancel();
        c.until().end();
    }

    private void beginPriority(Begin b, Peer from) {
        try {
            Session s = session(from);
            free(s, b.txn());
            ShardEngine as = engine(from);
            s.priority.add(b.txn());
            work(from, s, b.id(), b.txn(), PriorityWork.begin(() -> begin(as, b),
                    t -> new Began(b.id(), Specs.stamp(t.snapshot()))));
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(b.id(), e));
        }
    }

    /** Sends {@code work} to the job pool; its transaction is the session's again when it comes back ({@link #worked}). */
    private void work(Peer from, Session s, long id, long txn, PriorityWork work) {
        s.working.put(txn, work);
        priority.send(new RunPriority(from, id, txn, work));
    }

    /**
     * A priority transaction's call done: its client is answered, and what was held for the transaction meanwhile is
     * handled, up to the next call that goes to the job pool. If its session has ended, the transaction is closed.
     */
    @Subscribe(capacity = MAILBOX)
    public void worked(PriorityRan r) {
        PriorityWork work = r.work();
        Session s = sessions.get(r.peer());
        if (s == null || !s.working.remove(r.txn(), work)) {
            if (work.txn() != null) {
                try {
                    work.txn().close();
                } catch (RuntimeException ignored) {
                    // abandoned: nothing to tell
                }
            }
            return;
        }
        if (work.txn() == null) {
            s.priority.remove(r.txn());             // a begin refused
        } else {
            s.txns.put(r.txn(), work.txn());
        }
        switch (work.reply()) {
            case Began b -> began.send(r.peer(), b);
            case Inserted i -> inserted.send(r.peer(), i);
            case Done d -> done.send(r.peer(), d);
            case Refused x -> refused.send(r.peer(), x);
            default -> throw new IllegalStateException("not an answer to a begin or a write: " + work.reply());
        }
        while (!s.working.containsKey(r.txn())) {
            ArrayDeque<Held> held = s.held.get(r.txn());
            if (held == null || held.isEmpty()) {
                s.held.remove(r.txn());
                return;
            }
            held.removeFirst().request().run();
        }
    }

    /** A write made to a transaction, answering what the client is told. */
    private interface Write<T> extends Function<Txn, T> {
    }

    /**
     * Makes a write: {@code prepare} checks and decodes the request on this thread, and what it gives is run here, or on
     * the job pool for a priority transaction, which may have to wait for a claim.
     */
    private <T extends Record> void write(Peer from, long id, long txn, PeerSender<T> to, Supplier<Write<T>> prepare) {
        Session s;
        Txn t;
        Write<T> write;
        try {
            s = session(from);
            t = txn(from, txn);
            write = prepare.get();
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(id, e));
            return;
        }
        if (s.priority.contains(txn)) {
            work(from, s, id, txn, PriorityWork.write(t, () -> write.apply(t)));
        } else {
            answer(from, id, to, () -> write.apply(t));
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void snapshot(Snapshot s, Peer from) {
        if (later(from, s.id(), s.txn(), () -> snapshot(s, from))) {
            return;
        }
        answer(from, s.id(), began, () -> new Began(s.id(), Specs.stamp(txn(from, s.txn()).snapshot())));
    }

    @Subscribe(capacity = MAILBOX)
    public void commit(Commit c, Peer from) {
        if (later(from, c.id(), c.txn(), () -> commit(c, from))) {
            return;
        }
        Txn t;
        try {
            t = txn(from, c.txn());
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(c.id(), e));
            return;
        }
        session(from).txns.remove(c.txn());
        session(from).priority.remove(c.txn());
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
        if (later(from, () -> settle(s, from))) {
            return;
        }
        try {
            session(from);
            shard.settle(s.key(), engine(from).role()).whenComplete((o, x) -> {
                if (x != null) {
                    Throwable cause = x instanceof java.util.concurrent.CompletionException && x.getCause() != null
                            ? x.getCause() : x;
                    refused.send(from, Specs.refused(s.id(), cause));
                } else if (o.isPresent()) {
                    ended.send(from, new Ended(s.id(), Specs.outcome(o.get())));
                } else {
                    refused.send(from, new Refused(s.id(), Specs.NOT_APPLIED,
                            "the commit was not applied: its link was lost before it was decided, and now it never"
                                    + " will be", null));
                }
            });
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(s.id(), e));
        }
    }

    /**
     * A micro-commit (C-10): its writes applied to a transaction at the engine's snapshot now, or at the snapshot it
     * carries if the shard has applied it ({@link Shard#beginApplied}), each a write of its whole row, a delete or a
     * vector, and committed by its key, its outcome sent when it ends. One past the session's limit in flight is refused (C-12).
     * The key is the client's, so a resend after a lost link is answered with the first outcome. One that comes while the
     * first is in flight takes no room: a client that sends all it has again as its link is back may have the first
     * copies held for that link too.
     */
    @Subscribe(capacity = MAILBOX)
    public void stream(Stream s, Peer from) {
        if (later(from, () -> stream(s, from))) {
            return;
        }
        Session session = session(from);
        Txn t = null;
        try {
            if (s.key().length == 0) {
                throw new EngineException("a micro-commit without an idempotency key");
            }
            if (s.writes().isEmpty()) {
                throw new EngineException("a micro-commit of no writes");
            }
            java.nio.ByteBuffer key = java.nio.ByteBuffer.wrap(s.key());
            if (session.streaming.computeIfPresent(key, (k, copies) -> {
                copies.add(s.id());
                return copies;
            }) != null) {
                return;
            }
            int most = streamInflight(session);
            if (session.streaming.size() >= most) {
                throw new EngineException("more than " + most + " micro-commits in flight in this session"
                        + " (its role's stream.inflight, or knowledge.stream.inflight)");
            }
            Timestamp at = Specs.timestamp(s.snapshot());
            ShardEngine as = engine(from);
            t = shard.beginApplied(at, as.role());
            for (WriteSpec w : s.writes()) {
                if (w.vector() != null) {
                    Shard.write(t, new dev.vexelray.knowledge.api.Write(w.table(), Specs.id(w.rowId()), null,
                            Specs.vector(w.vector())));
                } else if (w.row() == null) {
                    t.delete(w.table(), Specs.id(w.rowId()));
                } else {
                    t.update(w.table(), idOf(from, w.table(), w.rowId()), row(from, w.table(), w.row()));
                }
            }
            Txn committing = t;
            t = null;
            session.streaming.put(key, new ArrayList<>());
            CompletableFuture<Outcome> outcome;
            try {
                outcome = committing.commitAsync(CommitOptions.idempotencyKey(s.key()));
            } catch (RuntimeException e) {
                session.streaming.remove(key);          // this one is refused below; no copy was heard meanwhile
                throw e;
            }
            outcome.whenComplete((o, x) -> {
                List<Long> copies = session.streaming.remove(key);
                if (x != null) {
                    Throwable cause = x instanceof java.util.concurrent.CompletionException && x.getCause() != null
                            ? x.getCause() : x;
                    refused.send(from, Specs.refused(s.id(), cause));
                    copies.forEach(id -> refused.send(from, Specs.refused(id, cause)));
                } else {
                    streamed.send(from, new Streamed(s.id(), s.key(), Specs.outcome(o)));
                    Outcome again = o instanceof Outcome.Duplicate ? o : new Outcome.Duplicate(o);
                    copies.forEach(id -> streamed.send(from, new Streamed(id, s.key(), Specs.outcome(again))));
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
        if (later(from, () -> abandon(a, from))) {
            return;
        }
        Session of = sessions.get(from);
        if (of.working.containsKey(a.txn())) {
            // Answered once the call under way is done and its claims are gone; what waits behind it never runs.
            ArrayDeque<Held> held = of.held.computeIfAbsent(a.txn(), t -> new ArrayDeque<>());
            held.forEach(h -> refused.send(from, new Refused(h.id(), Specs.REFUSED, "the transaction was abandoned",
                    null)));
            held.clear();
            held.add(new Held(a.id(), () -> abandon(a, from)));
            return;
        }
        of.covering.entrySet().removeIf(e -> {
            if (e.getValue().txn() != a.txn()) {
                return false;
            }
            giveUp(e.getValue());
            refused.send(from, new Refused(e.getKey(), Specs.REFUSED, "the transaction was abandoned", null));
            return true;
        });
        answer(from, a.id(), done, () -> {
            Session s = session(from);
            s.priority.remove(a.txn());
            Txn t = s.txns.remove(a.txn());
            if (t != null && !s.busy.contains(a.txn())) {
                t.close();                          // a busy one is closed when its query's reply comes
            }
            return new Done(a.id());
        });
    }

    // ---- reads and writes ----

    private List<ColumnType> types(Peer from, String table) {
        return engine(from).table(table).map(TableDef::types)
                .orElseThrow(() -> new EngineException("table " + table + " does not exist"));
    }

    /**
     * The types of {@code table} as stored, for a row a transaction has read: it checked the read at its snapshot,
     * which a revoke since does not change (A-15), so the session's view now is not asked.
     */
    private List<ColumnType> stored(String table) {
        return shard.table(table).map(TableDef::types)
                .orElseThrow(() -> new EngineException("table " + table + " does not exist"));
    }

    private List<ColumnType> typesOf(Id id) {
        return shard.tableOf(id.classifier()).map(TableDef::types)
                .orElseThrow(() -> new EngineException("no table has classifier " + id.classifier()));
    }

    /** The row of the request, checked against the table's types before it is decoded. */
    private Row row(Peer from, String table, RowBytes row) {
        List<ColumnType> want = types(from, table);
        if (!want.equals(Specs.types(row.types()))) {
            throw new EngineException("a row of " + table + " has the types " + Specs.types(row.types())
                    + ", not " + want);
        }
        return Specs.row(row);
    }

    @Subscribe(capacity = MAILBOX)
    public void get(Get g, Peer from) {
        if (later(from, g.id(), g.txn(), () -> get(g, from))) {
            return;
        }
        answer(from, g.id(), got, () -> new Got(g.id(), txn(from, g.txn()).get(g.table(), Specs.id(g.rowId()))
                .map(r -> Specs.row(stored(g.table()), r)).orElse(null)));
    }

    @Subscribe(capacity = MAILBOX)
    public void insert(Insert i, Peer from) {
        if (later(from, i.id(), i.txn(), () -> insert(i, from))) {
            return;
        }
        write(from, i.id(), i.txn(), inserted, () -> {
            Row row = row(from, i.table(), i.row());
            if (i.rowId() == null) {
                return t -> new Inserted(i.id(), Specs.id(t.insert(i.table(), row)));
            }
            Id id = idOf(from, i.table(), i.rowId());
            return t -> {
                t.update(i.table(), id, row);
                return new Inserted(i.id(), i.rowId());
            };
        });
    }

    /**
     * The ID {@code rowId} names, which must be one of {@code table}'s, or for an extension's table its base's: so a
     * client cannot write a row of one table under another's ID.
     */
    private Id idOf(Peer from, String table, byte[] rowId) {
        Id id = Specs.id(rowId);
        TableDef t = engine(from).table(table).orElseThrow(() -> new EngineException("table " + table + " does not exist"));
        String owner = t.extensionOf() != null ? t.extensionOf() : t.name();
        if (!shard.tableOf(id.classifier()).map(TableDef::name).equals(Optional.of(owner))) {
            throw new EngineException(id + " is not an ID of " + owner);
        }
        return id;
    }

    @Subscribe(capacity = MAILBOX)
    public void update(Update u, Peer from) {
        if (later(from, u.id(), u.txn(), () -> update(u, from))) {
            return;
        }
        write(from, u.id(), u.txn(), done, () -> {
            Id id = Specs.id(u.rowId());
            extends_(u.table(), id);
            Row row = row(from, u.table(), u.row());
            return t -> {
                t.update(u.table(), id, row);
                return new Done(u.id());
            };
        });
    }

    /**
     * An extension's row is written by its base's ID (a promote, over the wire): the ID must be of the base's table,
     * checked as a promote in process checks it, against the stored tables, since a role may promote with no grant on
     * the base (M6).
     */
    private void extends_(String table, Id id) {
        TableDef x = shard.table(table).orElse(null);
        if (x == null || x.extensionOf() == null) {
            return;
        }
        TableDef base = shard.table(x.extensionOf()).orElseThrow();
        if (shard.tableOf(id.classifier()).map(t -> !t.name().equals(base.name())).orElse(true)) {
            throw new EngineException(id + " is not a " + base.name() + ", which " + x.name() + " extends");
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void delete(Delete d, Peer from) {
        if (later(from, d.id(), d.txn(), () -> delete(d, from))) {
            return;
        }
        write(from, d.id(), d.txn(), done, () -> t -> {
            t.delete(d.table(), Specs.id(d.rowId()));
            return new Done(d.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void reparent(Reparent r, Peer from) {
        if (later(from, r.id(), r.txn(), () -> reparent(r, from))) {
            return;
        }
        write(from, r.id(), r.txn(), done, () -> t -> {
            t.reparent(Ref.of(Specs.id(r.rowId())), Ref.of(Specs.id(r.parent())));
            return new Done(r.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void embed(Embed e, Peer from) {
        if (later(from, e.id(), e.txn(), () -> embed(e, from))) {
            return;
        }
        write(from, e.id(), e.txn(), done, () -> t -> {
            t.embed(e.table(), Specs.id(e.rowId()), e.key(), Specs.vec(e.vec()), e.instruction());
            return new Done(e.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void unembed(Unembed u, Peer from) {
        if (later(from, u.id(), u.txn(), () -> unembed(u, from))) {
            return;
        }
        write(from, u.id(), u.txn(), done, () -> t -> {
            t.unembed(u.table(), Specs.id(u.rowId()), u.key());
            return new Done(u.id());
        });
    }

    @Subscribe(capacity = MAILBOX)
    public void vector(Vector v, Peer from) {
        if (later(from, v.id(), v.txn(), () -> vector(v, from))) {
            return;
        }
        answer(from, v.id(), vectors, () -> Specs.vectorFound(v.id(),
                txn(from, v.txn()).vector(v.table(), Specs.id(v.rowId()), v.key())));
    }

    @Subscribe(capacity = MAILBOX)
    public void spaceAt(SpaceAt s, Peer from) {
        if (later(from, s.id(), s.txn(), () -> spaceAt(s, from))) {
            return;
        }
        answer(from, s.id(), described, () -> new Described(s.id(), null, null,
                Specs.space(txn(from, s.txn()).embedding(s.name()).orElse(null))));
    }

    // ---- cursors ----

    /** A scan's rows, read ahead by one so its last page says it is the last. */
    private static final class RowsCursor implements Cursor {
        private final long txn;
        private final RowCursor rows;
        private final List<ColumnType> types;
        private boolean ahead;

        RowsCursor(long txn, RowCursor rows, List<ColumnType> types) {
            this.txn = txn;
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
        if (later(from, sc.id(), sc.txn(), () -> scan(sc, from))) {
            return;
        }
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(),
                () -> new RowsCursor(sc.txn(), txn(from, sc.txn()).scan(sc.table()), stored(sc.table()))));
    }

    @Subscribe(capacity = MAILBOX)
    public void scanIndex(ScanIndex sc, Peer from) {
        if (later(from, sc.id(), sc.txn(), () -> scanIndex(sc, from))) {
            return;
        }
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(), () -> {
            TableDef table = shard.tableOfIndex(sc.index()).filter(x -> engine(from).table(x.name()).isPresent())
                    .orElseThrow(() -> new EngineException("no index " + sc.index()));
            return new RowsCursor(sc.txn(), txn(from, sc.txn()).scanIndex(sc.index(), Specs.range(sc.range())), table.types());
        }));
    }

    @Subscribe(capacity = MAILBOX)
    public void scanUnder(ScanUnder sc, Peer from) {
        if (later(from, sc.id(), sc.txn(), () -> scanUnder(sc, from))) {
            return;
        }
        answer(from, sc.id(), pages, () -> open(from, sc.id(), sc.cursor(), sc.page(),
                () -> new RowsCursor(sc.txn(), txn(from, sc.txn()).scanUnder(sc.table(), Specs.id(sc.ancestor())),
                        stored(sc.table()))));
    }

    /** Hands the query to the job pool, with its transaction, which is busy until the reply ({@link #ran}). */
    @Subscribe(capacity = MAILBOX)
    public void query(Query q, Peer from) {
        if (later(from, q.id(), q.txn(), () -> query(q, from))) {
            return;
        }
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

    /**
     * The transaction {@code cursor} reads, whose next page waits as the transaction's other requests do: a client may
     * insert as it scans, and not wait for the inserts. None, -1, for a query's result, which is read already.
     */
    private long scanned(Peer from, long cursor) {
        Session s = sessions.get(from);
        return s != null && s.cursors.get(cursor) instanceof RowsCursor c ? c.txn : -1;
    }

    @Subscribe(capacity = MAILBOX)
    public void nextPage(NextPage n, Peer from) {
        if (later(from, n.id(), scanned(from, n.cursor()), () -> nextPage(n, from))) {
            return;
        }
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
        if (later(from, c.id(), scanned(from, c.cursor()), () -> closeCursor(c, from))) {
            return;
        }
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
        if (later(from, e.id(), e.txn(), () -> explain(e, from))) {
            return;
        }
        answer(from, e.id(), planned, () -> new Planned(e.id(),
                Specs.plan(txn(from, e.txn()).explain(Specs.ir(e.ir())))));
    }

    // ---- the schema ----

    @Subscribe(capacity = MAILBOX)
    public void alter(Alter a, Peer from) {
        if (later(from, () -> alter(a, from))) {
            return;
        }
        Ddl ddl;
        CoverageWait filling;
        try {
            ddl = Specs.ddl(a);
            filling = shard.filling(ddl, engine(from).role());
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(a.id(), e));
            return;
        }
        await(from, a.id(), -1, a.within(), filling, why -> answer(from, a.id(), ended, () ->
                new Ended(a.id(), Specs.outcome(why.isEmpty() ? engine(from).ddl(ddl)
                        : new Outcome.ConstraintViolated(why)))));
    }

    /** Hands out embedding work, on the job pool (slice 6 plan §6.8). */
    @Subscribe(capacity = MAILBOX)
    public void takeWork(TakeWork w, Peer from) {
        if (later(from, () -> takeWork(w, from))) {
            return;
        }
        try {
            takes.send(new RunTake(from, w.id(), engine(from).role(), w.space(), w.n()));
        } catch (RuntimeException e) {
            refused.send(from, Specs.refused(w.id(), e));
        }
    }

    /** Work handed out, for its client. If that is gone, the work comes round again when its lease ends. */
    @Subscribe(capacity = MAILBOX)
    public void taken(TakeRan r) {
        if (r.refused() != null) {
            refused.send(r.peer(), r.refused());
        } else {
            works.send(r.peer(), r.work());
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void askCoverage(AskCoverage c, Peer from) {
        if (later(from, () -> askCoverage(c, from))) {
            return;
        }
        answer(from, c.id(), coverages, () -> Specs.coverage(c.id(), engine(from).coverage(c.space())));
    }

    @Subscribe(capacity = MAILBOX)
    public void register(Register r, Peer from) {
        if (later(from, () -> register(r, from))) {
            return;
        }
        answer(from, r.id(), ended, () -> {
            Outcome o = engine(from).register(Specs.definitions(r));
            return new Ended(r.id(), Specs.outcome(o));
        });
    }

    /**
     * A change to roles, grants, policies or credentials, made as the session's role, which the catalog checks
     * (M6 plan §6.3): a credential arrives as its verifier only.
     */
    @Subscribe(capacity = MAILBOX)
    public void secure(Secure s, Peer from) {
        if (later(from, () -> secure(s, from))) {
            return;
        }
        answer(from, s.id(), ended, () -> new Ended(s.id(),
                Specs.outcome(engine(from).security().change(SecuritySpecs.change(s)))));
    }

    /** A read of roles, grants, policies or tokens, as the session's role sees them (A-20). */
    @Subscribe(capacity = MAILBOX)
    public void inspect(Inspect i, Peer from) {
        if (later(from, () -> inspect(i, from))) {
            return;
        }
        answer(from, i.id(), inspected, () -> inspected(i, engine(from).security()));
    }

    /** A read of the security audit, which needs AUDIT_READ (A-14). */
    @Subscribe(capacity = MAILBOX)
    public void readAudit(ReadAudit r, Peer from) {
        if (later(from, () -> readAudit(r, from))) {
            return;
        }
        answer(from, r.id(), audited, () -> new Audited(r.id(), engine(from).security()
                .audit(Specs.timestamp(r.from()), Specs.timestamp(r.to())).stream()
                .map(SecuritySpecs::event).toList()));
    }

    /** The open priority transactions, which needs ADMIN (slice 6). */
    @Subscribe(capacity = MAILBOX)
    public void priorities(Priorities p, Peer from) {
        if (later(from, () -> priorities(p, from))) {
            return;
        }
        answer(from, p.id(), priorities, () -> new PriorityList(p.id(), engine(from).security().priorities().stream()
                .map(SecuritySpecs::priority).toList(), false));
    }

    /** How the shard's replicas stand, which needs ADMIN (slice 7). */
    @Subscribe(capacity = MAILBOX)
    public void replicas(AskReplicas r, Peer from) {
        if (later(from, () -> replicas(r, from))) {
            return;
        }
        answer(from, r.id(), replicas, () -> new ReplicaList(r.id(), engine(from).replicas().list().stream()
                .map(ReplicaSpec::of).toList()));
    }

    /** Ends a priority transaction, whoever's it is, which needs ADMIN (slice 6). */
    @Subscribe(capacity = MAILBOX)
    public void endPriority(EndPriority p, Peer from) {
        if (later(from, () -> endPriority(p, from))) {
            return;
        }
        answer(from, p.id(), priorities, () -> new PriorityList(p.id(), List.of(),
                engine(from).security().endPriority(p.priority())));
    }

    static Inspected inspected(Inspect i, dev.vexelray.knowledge.api.security.Security s) {
        List<RoleSpec> roles = List.of();
        List<String> names = List.of();
        List<GrantSpec> grants = List.of();
        List<PolicySpec> policies = List.of();
        List<TokenSpec> tokens = List.of();
        boolean on = false;
        switch (i.kind()) {
            case "role" -> roles = s.role(i.name()).map(SecuritySpecs::role).stream().toList();
            case "roles" -> roles = s.roles().stream().map(SecuritySpecs::role).toList();
            case "memberOf" -> names = s.memberOf(i.name());
            case "grants" -> grants = s.grants(i.name()).stream().map(SecuritySpecs::grant).toList();
            case "tokens" -> tokens = s.tokens(i.name()).stream().map(SecuritySpecs::token).toList();
            case "policies" -> policies = s.policies(i.name()).stream().map(SecuritySpecs::policy).toList();
            case "rowSecurity" -> on = s.rowSecurity(i.name());
            case "owner" -> names = s.owner(i.name()).stream().toList();
            default -> throw new EngineException("no security read of kind " + i.kind());
        }
        return new Inspected(i.id(), roles, names, grants, policies, on, tokens);
    }

    @Subscribe(capacity = MAILBOX)
    public void describe(Describe d, Peer from) {
        if (later(from, () -> describe(d, from))) {
            return;
        }
        answer(from, d.id(), described, () -> switch (d.kind()) {
            case "table" -> new Described(d.id(), Specs.table(engine(from).table(d.name()).orElse(null)), null, null);
            case "graph" -> new Described(d.id(), null, Specs.graph(engine(from).graph(d.name()).orElse(null)), null);
            case "embedding" -> new Described(d.id(), null, null,
                    Specs.space(engine(from).embedding(d.name()).orElse(null)));
            case "classifier" -> new Described(d.id(),
                    Specs.table(seen(from, shard.tableOf(classifier(d.name()))).orElse(null)), null, null);
            case "index" -> new Described(d.id(), Specs.table(seen(from, shard.tableOfIndex(d.name())).orElse(null)),
                    null, null);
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
        if (later(from, () -> ids(i, from))) {
            return;
        }
        answer(from, i.id(), blocks, () -> {
            if (engine(from).table(i.table()).isEmpty()) {
                throw new EngineException("table " + i.table() + " does not exist");
            }
            return new IdBlock(i.id(), i.table(), Specs.ids(shard.ids(i.table(), i.count())));
        });
    }
}
