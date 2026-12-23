package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.auth.Crypto;
import dev.vexelray.knowledge.auth.ScramClient;
import dev.vexelray.knowledge.time.SecretEntropy;
import dev.vexelray.knowledge.wire.Challenge;
import dev.vexelray.knowledge.wire.Hello;
import dev.vexelray.knowledge.wire.Inspect;
import dev.vexelray.knowledge.wire.Inspected;
import dev.vexelray.knowledge.wire.ReadAudit;
import dev.vexelray.knowledge.wire.Audited;
import dev.vexelray.knowledge.wire.Secure;
import dev.vexelray.knowledge.wire.Priorities;
import dev.vexelray.knowledge.wire.PriorityList;
import dev.vexelray.knowledge.wire.AskReplicas;
import dev.vexelray.knowledge.wire.ReplicaList;
import dev.vexelray.knowledge.wire.Proof;
import dev.vexelray.knowledge.wire.Welcome;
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
import dev.vexelray.knowledge.wire.EndPriority;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Changes;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.FeedLost;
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
import dev.vexelray.knowledge.wire.Unsubscribe;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Watermark;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;
import dev.vexelray.knowledge.wire.AskCoverage;
import dev.vexelray.knowledge.wire.CoverageFound;
import dev.vexelray.knowledge.wire.TakeWork;
import dev.vexelray.knowledge.wire.WorkList;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.link.LinkState;
import sibarum.atchung.Sender;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

/**
 * The client runtime's one daemon (slice 5 plan C-3): it holds the link to the server's accept end. The application's
 * threads, outside the runtime, send requests through its senders, each a publish from outside its round (G2), and
 * wait on a future that this daemon completes when the reply naming the request arrives. A refusal fails the future
 * with the server's text.
 *
 * <p><b>A lost link</b> (C-6). The runtime's connect end tries again with backoff, and holds what is sent meanwhile;
 * each connection is a new session on the server, which abandons the old one's transactions and cursors. So when the
 * link drops:
 * <ul>
 *   <li>the {@link #session} number rises, and a request made for an older one, a transaction's or a cursor's, fails at
 *       once with {@code link lost};</li>
 *   <li>a request still waiting fails the same way, except a commit, which is resent by its idempotency key as a
 *       {@link Settle} once the link is back, and answered with its first outcome, or refused as not applied;</li>
 *   <li>a micro-commit ({@link Stream}) holds its whole write set, so it is sent again whole, under the same key, and
 *       is applied once: if the first was decided, the server answers the resend as a duplicate, and its caller gets
 *       the first outcome;</li>
 *   <li>a request for a block of IDs is sent again; a block the cut took is a gap;</li>
 *   <li>a commit sent longer ago than {@link #SETTLE_WITHIN_NANOS} is not settled or resent, since the server forgets
 *       keys after its idempotency window, and fails as unknown.</li>
 * </ul>
 * A request made for no session in particular, such as a begin, is held while the link is down and sent once it is
 * back. Only a link closed or refused for good fails everything.
 *
 * <p>Paced back to back, as the server's {@code Sessions} is: a caller waits on every reply.
 */
@Daemon(name = "client-link", frame = Daemon.BACK_TO_BACK)
public final class ClientLink {

    /** The connect end's name, and its link's key in {@link LinkState}. */
    public static final String END = "server";

    /**
     * How many replies may wait in a mailbox at once: one per request in flight, and an application may have many, as
     * commits sent with {@code commitAsync}.
     */
    static final int MAILBOX = 4096;

    private final Sender<Begin> begin;
    private final Sender<Snapshot> snapshot;
    private final Sender<Commit> commit;
    private final Sender<Abandon> abandon;
    private final Sender<Get> get;
    private final Sender<Insert> insert;
    private final Sender<Update> update;
    private final Sender<Delete> delete;
    private final Sender<Reparent> reparent;
    private final Sender<Embed> embed;
    private final Sender<Unembed> unembed;
    private final Sender<Vector> vector;
    private final Sender<SpaceAt> spaceAt;
    private final Sender<Scan> scan;
    private final Sender<ScanIndex> scanIndex;
    private final Sender<ScanUnder> scanUnder;
    private final Sender<Query> query;
    private final Sender<NextPage> nextPage;
    private final Sender<CloseCursor> closeCursor;
    private final Sender<Explain> explain;
    private final Sender<Alter> alter;
    private final Sender<Register> register;
    private final Sender<Describe> describe;
    private final Sender<Secure> secure;
    private final Sender<Inspect> inspect;
    private final Sender<ReadAudit> readAudit;
    private final Sender<Ids> ids;
    private final Sender<Priorities> priorities;
    private final Sender<AskReplicas> askReplicas;
    private final Sender<EndPriority> endPriority;
    private final Sender<TakeWork> takeWork;
    private final Sender<AskCoverage> askCoverage;
    private final Sender<Settle> settle;
    private final Sender<Stream> stream;
    private final Sender<dev.vexelray.knowledge.wire.Subscribe> subscribe;
    private final Sender<Unsubscribe> unsubscribe;

    /** The changefeeds listening, by the feed numbers this client gave them. */
    final Map<Long, ClientChangefeed> feeds = new java.util.concurrent.ConcurrentHashMap<>();

    /** A request made for no session in particular. */
    public static final long ANY = -1;

    /**
     * How long after its commit was sent a lost link's commit is still settled: half the server's default idempotency
     * window (10 min), so the key it is settled by is still remembered.
     */
    static final long SETTLE_WITHIN_NANOS = TimeUnit.MINUTES.toNanos(5);

    /**
     * A request waiting for its reply. {@code key} is a commit's idempotency key, by which it is settled; {@code again}
     * is a request sent again whole after a lost link, a micro-commit or a block of IDs, or null; {@code resent} says it
     * has been.
     */
    private record Waiting(CompletableFuture<Record> reply, byte[] key, long sent, boolean settling, long begins,
                           String onLoss, Record again, boolean resent) {
    }

    /**
     * Begins given up on when the link dropped, by request id: the transaction each would open. One sent as the link
     * dropped is held and delivered to the next session, which opens it; its {@link Began} then finds it here, and it
     * is abandoned, so the server holds nothing this client has forgotten.
     */
    private final Map<Long, Long> orphans = new HashMap<>();        // guarded by lock

    private final AtomicLong settles = new AtomicLong();
    private final AtomicLong settledDecided = new AtomicLong();
    private final AtomicLong settledNot = new AtomicLong();
    private final AtomicLong resends = new AtomicLong();
    private final AtomicLong resentDecided = new AtomicLong();
    final AtomicLong resubscribed = new AtomicLong();

    private final Object lock = new Object();
    private final Map<Long, Waiting> waiting = new HashMap<>();     // guarded by lock
    private long next;                                               // guarded by lock
    private long session;                                            // guarded by lock
    private String lost;                                             // guarded by lock: lost for good

    public ClientLink(Sender<Begin> begin, Sender<Snapshot> snapshot, Sender<Commit> commit, Sender<Abandon> abandon,
                      Sender<Get> get, Sender<Insert> insert, Sender<Update> update, Sender<Delete> delete,
                      Sender<Reparent> reparent, Sender<Embed> embed, Sender<Unembed> unembed, Sender<Vector> vector,
                      Sender<SpaceAt> spaceAt, Sender<Scan> scan, Sender<ScanIndex> scanIndex,
                      Sender<ScanUnder> scanUnder, Sender<Query> query, Sender<NextPage> nextPage,
                      Sender<CloseCursor> closeCursor, Sender<Explain> explain, Sender<Alter> alter,
                      Sender<Register> register, Sender<Describe> describe, Sender<Ids> ids,
                      Sender<Settle> settle, Sender<Stream> stream,
                      Sender<dev.vexelray.knowledge.wire.Subscribe> subscribe, Sender<Unsubscribe> unsubscribe,
                      Sender<Hello> hello, Sender<Proof> proof, Sender<Secure> secure, Sender<Inspect> inspect,
                      Sender<ReadAudit> readAudit, Sender<Priorities> priorities, Sender<EndPriority> endPriority,
                      Sender<TakeWork> takeWork, Sender<AskCoverage> askCoverage, Sender<AskReplicas> askReplicas) {
        this.askReplicas = askReplicas;
        this.takeWork = takeWork;
        this.askCoverage = askCoverage;
        this.priorities = priorities;
        this.endPriority = endPriority;
        this.readAudit = readAudit;
        this.secure = secure;
        this.inspect = inspect;
        this.hello = hello;
        this.proof = proof;
        this.begin = begin;
        this.snapshot = snapshot;
        this.commit = commit;
        this.abandon = abandon;
        this.get = get;
        this.insert = insert;
        this.update = update;
        this.delete = delete;
        this.reparent = reparent;
        this.embed = embed;
        this.unembed = unembed;
        this.vector = vector;
        this.spaceAt = spaceAt;
        this.scan = scan;
        this.scanIndex = scanIndex;
        this.scanUnder = scanUnder;
        this.query = query;
        this.nextPage = nextPage;
        this.closeCursor = closeCursor;
        this.explain = explain;
        this.alter = alter;
        this.register = register;
        this.describe = describe;
        this.ids = ids;
        this.settle = settle;
        this.stream = stream;
        this.subscribe = subscribe;
        this.unsubscribe = unsubscribe;
    }

    // ---- logging in (M6 plan A-8) ----

    /**
     * The mechanism by which the owner logs in over an in-VM link, without credentials (A-12): the server's
     * {@code Sessions.OWNER}, named here so the client names no server code.
     */
    static final String OWNER = "OWNER";

    private final Sender<Hello> hello;
    private final Sender<Proof> proof;
    private final SecretEntropy entropy = Crypto.secretEntropy();

    /** The credentials' client end, or null for the owner; set by {@link #login}. */
    private ScramClient scram;                                       // guarded by lock
    private boolean loginAsked;                                      // guarded by lock
    private boolean connected;                                       // guarded by lock
    /** Whether this connection's session has logged in. */
    private boolean in;                                              // guarded by lock
    /** The exchange of this connection, and the ids of its Hello and Proof. */
    private ScramClient.Exchange exchange;                           // guarded by lock
    private long helloId = -1;                                       // guarded by lock
    private long proofId = -1;                                       // guarded by lock
    /** Those of the last connection that sent any: its refusal may be handled after its drop. */
    private long droppedHello = -2;                                  // guarded by lock
    private long droppedProof = -2;                                  // guarded by lock
    private final CompletableFuture<String> loggedIn = new CompletableFuture<>();

    /**
     * Logs in with {@code credentials}, or as the owner over an in-VM link if null, and again after every reconnect: a
     * reconnect is a new session, which logs in before anything is sent on it. Answers the role, once the first login
     * is done; a refusal fails it, and this link for good, since the credentials will not do better a second time. The
     * server closes the link of a login it refuses, and the connect end makes it again: nothing logs in on that one.
     */
    public CompletableFuture<String> login(Credentials credentials) {
        Hello first;
        synchronized (lock) {
            if (loginAsked) {
                throw new IllegalStateException("login is asked once");
            }
            loginAsked = true;
            scram = credentials == null ? null : ScramClient.of(credentials);
            first = connected ? hello() : null;
        }
        if (first != null) {
            hello.send(first);
        }
        return loggedIn;
    }

    /** This connection's Hello, if the credentials are known and not refused. Called with the lock held. */
    private Hello hello() {
        if (!loginAsked || helloId >= 0 || lost != null) {
            return null;
        }
        helloId = ++next;
        if (scram == null) {
            exchange = null;
            return new Hello(helloId, ClientEngine.WITHIN_MILLIS, OWNER, "");
        }
        exchange = scram.start(entropy);
        return new Hello(helloId, ClientEngine.WITHIN_MILLIS, scram.mechanism(), exchange.first());
    }

    @Subscribe(capacity = MAILBOX)
    public void challenge(Challenge c) {
        Proof p;
        synchronized (lock) {
            if (c.id() != helloId || exchange == null) {
                return;
            }
            try {
                proofId = ++next;
                p = new Proof(proofId, ClientEngine.WITHIN_MILLIS, exchange.respond(c.serverFirst()));
            } catch (EngineException e) {
                failLogin(e.getMessage());
                return;
            }
        }
        proof.send(p);
    }

    @Subscribe(capacity = MAILBOX)
    public void welcome(Welcome w) {
        synchronized (lock) {
            boolean ours = exchange == null ? w.id() == helloId : w.id() == proofId;
            if (!ours) {
                return;
            }
            if (exchange != null) {
                try {
                    exchange.verify(w.serverFinal());
                } catch (EngineException e) {
                    failLogin(e.getMessage());
                    return;
                }
            }
            in = true;
        }
        loggedIn.complete(w.role());
    }

    /** Forgets this connection's login, keeping its ids for a refusal still to be handled. Called with the lock held. */
    private void forgetLogin() {
        in = false;
        if (helloId >= 0) {
            droppedHello = helloId;
            droppedProof = proofId >= 0 ? proofId : -2;
        }
        helloId = -1;
        proofId = -1;
    }

    /** A login refused: everything fails, for good. Called with the lock held. */
    private void failLogin(String why) {
        lost = why;
        session++;
        List<Waiting> all = new ArrayList<>(waiting.values());
        waiting.clear();
        EngineException x = new EngineException(why);
        loggedIn.completeExceptionally(x);
        all.forEach(w -> w.reply().completeExceptionally(x));
        new ArrayList<>(feeds.values()).forEach(f -> f.ended(why));
    }

    // ---- asking ----

    /** The session requests go to now: it rises each time the link drops (C-6). */
    public long session() {
        synchronized (lock) {
            return session;
        }
    }

    /** Sends a request for no session in particular: {@link #send(long, LongFunction)} with {@link #ANY}. */
    public CompletableFuture<Record> send(LongFunction<Record> make) {
        return send(ANY, make);
    }

    /**
     * Sends the request {@code make} builds with a new request id, and answers the future of its reply. A refusal
     * completes it exceptionally with an {@link EngineException} carrying the server's text.
     *
     * @param session the {@link #session} the request belongs to, as a transaction's does; {@link #ANY} for none. A
     *                request for a session the link has since lost fails at once.
     */
    public CompletableFuture<Record> send(long session, LongFunction<Record> make) {
        long id;
        Record request;
        CompletableFuture<Record> reply = new CompletableFuture<>();
        synchronized (lock) {
            if (lost != null) {
                return CompletableFuture.failedFuture(new EngineException("link lost: " + lost));
            }
            if (session != ANY && session != this.session) {
                return CompletableFuture.failedFuture(new EngineException(LINK_LOST));
            }
            id = ++next;
            request = make.apply(id);
            byte[] key = request instanceof Commit c && c.key().length > 0 ? c.key() : null;
            Record again = request instanceof Stream || request instanceof Ids ? request : null;
            waiting.put(id, new Waiting(reply, key, System.nanoTime(), false, request instanceof Begin b ? b.txn() : -1,
                    onLoss(session, request), again, false));
        }
        try {
            emit(request);
        } catch (IllegalArgumentException e) {
            synchronized (lock) {
                waiting.remove(id);
            }
            throw e;
        }
        return reply;
    }

    /** How many commits have been resent to be settled after a lost link: each resend counts, so one lost twice is two. */
    public long settles() {
        return settles.get();
    }

    /** How many resends were answered with the first outcome under their key: decided before the link was lost. */
    public long settledDecided() {
        return settledDecided.get();
    }

    /** How many resends were answered as not applied: the link was lost before the commit was decided. */
    public long settledNotApplied() {
        return settledNot.get();
    }

    /** How many micro-commits have been sent again after a lost link: each resend counts. */
    public long resends() {
        return resends.get();
    }

    /** How many resent micro-commits were answered as duplicates: decided before the link was lost. */
    public long resentDecided() {
        return resentDecided.get();
    }

    /** How many times a changefeed has subscribed again, after a lost link, a gap, or falling behind (C-9). */
    public long resubscribed() {
        return resubscribed.get();
    }

    /** What a request waiting when the link dropped fails with: whether what it asked for may yet have been done. */
    private static String onLoss(long session, Record request) {
        return switch (request) {
            case Alter a -> "link lost: whether the schema change was applied is unknown";
            case Register r -> "link lost: whether the registration was applied is unknown";
            case Describe d -> "link lost before the server answered";
            case Secure s -> "link lost: whether the security change was applied is unknown";
            case Inspect i -> "link lost before the server answered";
            case ReadAudit r -> "link lost before the server answered";
            case Priorities p -> "link lost before the server answered";
            case AskReplicas r -> "link lost before the server answered";
            case EndPriority e -> "link lost: whether the priority transaction was ended is unknown";
            case Ids i -> "link lost before the server answered";
            case TakeWork t -> "link lost before the server answered";
            case AskCoverage c -> "link lost before the server answered";
            default -> LINK_LOST;
        };
    }

    /**
     * {@code x}, a refusal, made again on the caller's thread, so its stack is the caller's: of the same type where
     * the type means something to the caller ({@code QueryTooLarge}, {@code AccessDenied}, {@code WriteRefused}).
     */
    static EngineException again(EngineException x) {
        EngineException made = switch (x) {
            case QueryTooLarge q -> new QueryTooLarge(q.getMessage());
            case dev.vexelray.knowledge.api.WriteRefused w ->
                    new dev.vexelray.knowledge.api.WriteRefused(w.outcome());
            case dev.vexelray.knowledge.api.security.AccessDenied d ->
                    new dev.vexelray.knowledge.api.security.AccessDenied(d.getMessage());
            default -> new EngineException(x.getMessage());
        };
        made.initCause(x);
        return made;
    }

    /** What a request of a session the link has lost fails with. */
    static final String LINK_LOST = "link lost: the server abandoned this transaction with its session";

    private void emit(Record request) {
        switch (request) {
            case Settle r -> settle.send(r);
            case Stream r -> stream.send(r);
            case dev.vexelray.knowledge.wire.Subscribe r -> subscribe.send(r);
            case Unsubscribe r -> unsubscribe.send(r);
            case Begin r -> begin.send(r);
            case Snapshot r -> snapshot.send(r);
            case Commit r -> commit.send(r);
            case Abandon r -> abandon.send(r);
            case Get r -> get.send(r);
            case Insert r -> insert.send(r);
            case Update r -> update.send(r);
            case Delete r -> delete.send(r);
            case Reparent r -> reparent.send(r);
            case Embed r -> embed.send(r);
            case Unembed r -> unembed.send(r);
            case Vector r -> vector.send(r);
            case SpaceAt r -> spaceAt.send(r);
            case Scan r -> scan.send(r);
            case ScanIndex r -> scanIndex.send(r);
            case ScanUnder r -> scanUnder.send(r);
            case Query r -> query.send(r);
            case NextPage r -> nextPage.send(r);
            case CloseCursor r -> closeCursor.send(r);
            case Explain r -> explain.send(r);
            case Alter r -> alter.send(r);
            case Register r -> register.send(r);
            case Describe r -> describe.send(r);
            case Ids r -> ids.send(r);
            case Secure r -> secure.send(r);
            case Inspect r -> inspect.send(r);
            case ReadAudit r -> readAudit.send(r);
            case Priorities r -> priorities.send(r);
            case AskReplicas r -> askReplicas.send(r);
            case EndPriority r -> endPriority.send(r);
            case TakeWork r -> takeWork.send(r);
            case AskCoverage r -> askCoverage.send(r);
            default -> throw new IllegalArgumentException("not a request this client sends: " + request);
        }
    }

    /**
     * Asks: sends the request and waits for its reply, of type {@code reply}, at most {@code withinMillis}.
     *
     * @throws EngineException if it is refused, the link is lost, or no reply comes in time
     */
    public <R extends Record> R ask(Class<R> reply, long withinMillis, LongFunction<Record> make) {
        return await(reply, withinMillis, send(make));
    }

    /** Asks for a request of {@code session}, as {@link #send(long, LongFunction)} sends it. */
    public <R extends Record> R ask(long session, Class<R> reply, long withinMillis, LongFunction<Record> make) {
        return await(reply, withinMillis, send(session, make));
    }

    /** Waits for a reply already asked for. */
    public static <R extends Record> R await(Class<R> reply, long withinMillis, CompletableFuture<Record> future) {
        Record r;
        try {
            r = future.get(withinMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for the server", e);
        } catch (ExecutionException e) {
            // Thrown again on the caller's thread, as the engine in process would throw it there.
            if (e.getCause() instanceof EngineException x) {
                throw again(x);
            }
            throw new EngineException("the server's answer failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new EngineException("no answer from the server within " + withinMillis + " ms (its deadline)", e);
        }
        if (!reply.isInstance(r)) {
            throw new EngineException("the server answered " + r.getClass().getSimpleName() + ", not "
                    + reply.getSimpleName());
        }
        return reply.cast(r);
    }

    private Waiting taken(long id) {
        synchronized (lock) {
            return waiting.remove(id);
        }
    }

    private void complete(long id, Record reply) {
        Waiting w = taken(id);
        if (w != null) {
            if (w.settling()) {
                settledDecided.incrementAndGet();
            }
            w.reply().complete(reply);
        }
    }

    // ---- hearing ----

    @Subscribe(capacity = MAILBOX)
    public void done(Done r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void began(Began r) {
        complete(r.id(), r);
        Abandon orphan = null;
        synchronized (lock) {
            Long txn = orphans.remove(r.id());
            if (txn != null) {
                orphan = new Abandon(++next, ClientEngine.WITHIN_MILLIS, txn);
            }
        }
        if (orphan != null) {
            abandon.send(orphan);       // its answer is waited for by nobody
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void got(Got r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void inserted(Inserted r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void page(Page r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void planned(Planned r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void vectorFound(VectorFound r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void ended(Ended r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void described(Described r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void inspected(Inspected r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void audited(Audited r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void replicaList(ReplicaList r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void priorityList(PriorityList r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void workList(WorkList r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void coverageFound(CoverageFound r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void idBlock(IdBlock r) {
        complete(r.id(), r);
    }

    /**
     * A micro-commit's outcome. One sent again after a lost link and answered as a duplicate was decided before the
     * cut: its caller gets the first outcome, since it sent the commit once.
     */
    @Subscribe(capacity = MAILBOX)
    public void streamed(Streamed r) {
        Waiting w = taken(r.id());
        if (w == null) {
            return;
        }
        Streamed reply = r;
        if (w.resent() && r.outcome() != null && r.outcome().original() != null) {
            resentDecided.incrementAndGet();
            reply = new Streamed(r.id(), r.key(), r.outcome().original());
        }
        w.reply().complete(reply);
    }

    // ---- changefeeds: each record to the feed it names, if one listens ----

    @Subscribe(capacity = MAILBOX)
    public void changes(Changes r) {
        ClientChangefeed f = feeds.get(r.feed());
        if (f != null) {
            f.changes(r);
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void watermark(Watermark r) {
        ClientChangefeed f = feeds.get(r.feed());
        if (f != null) {
            f.watermark(r);
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void feedLost(FeedLost r) {
        ClientChangefeed f = feeds.get(r.feed());
        if (f != null) {
            f.lost(r);
        }
    }

    @Subscribe(capacity = MAILBOX)
    public void refused(Refused r) {
        synchronized (lock) {
            if (r.id() == helloId || r.id() == proofId || r.id() == droppedHello || r.id() == droppedProof) {
                failLogin("authentication failed: " + r.message());
                return;
            }
        }
        Waiting w = taken(r.id());
        if (w != null) {
            if (w.settling() && Specs.NOT_APPLIED.equals(r.kind())) {
                settledNot.incrementAndGet();
            }
            w.reply().completeExceptionally(Specs.exception(r));
        }
    }

    /**
     * The link dropped, or ended for good. Dropped, the session is lost and a new one begins: what was waiting fails,
     * except the commits, which are settled by their keys once the link is back. Ended, everything fails.
     */
    @Subscribe(key = END)
    public void link(LinkState state) {
        switch (state.state()) {
            case LinkState.CONNECTED -> connected();
            case LinkState.DISCONNECTED -> dropped();
            case LinkState.LOST, LinkState.CLOSED, LinkState.REFUSED -> {
                List<Waiting> all;
                String why = state.state() + (state.why().isEmpty() ? "" : ": " + state.why());
                synchronized (lock) {
                    lost = why;
                    session++;
                    orphans.clear();
                    all = new ArrayList<>(waiting.values());
                    waiting.clear();
                }
                EngineException x = new EngineException("link lost: " + why);
                all.forEach(w -> w.reply().completeExceptionally(x));
                new ArrayList<>(feeds.values()).forEach(f -> f.ended(why));
            }
            default -> {
            }
        }
    }

    /** A connection made: a new session, which logs in before anything is sent on it. */
    private void connected() {
        Hello h;
        synchronized (lock) {
            connected = true;
            forgetLogin();
            h = hello();
        }
        if (h != null) {
            hello.send(h);
        }
    }

    private void dropped() {
        synchronized (lock) {
            connected = false;
            forgetLogin();
        }
        List<Waiting> failed = new ArrayList<>();
        List<Record> resent = new ArrayList<>();
        Map<Long, Waiting> retried = new HashMap<>();
        long now = System.nanoTime();
        long streams = 0;
        long settling = 0;
        synchronized (lock) {
            session++;
            for (Map.Entry<Long, Waiting> e : new java.util.TreeMap<>(waiting).entrySet()) {     // in the order sent
                Waiting w = e.getValue();
                if (w.again() instanceof Ids i) {
                    long id = ++next;
                    resent.add(new Ids(id, i.within(), i.table(), i.count()));
                    retried.put(id, w);
                } else if (w.again() instanceof Stream s) {
                    if (now - w.sent() > SETTLE_WITHIN_NANOS) {
                        w.reply().completeExceptionally(new EngineException("link lost: whether the micro-commit was"
                                + " applied is unknown, since it was sent too long ago to be sent again by its key"));
                        continue;
                    }
                    long id = ++next;
                    Stream again = new Stream(id, s.within(), s.key(), s.snapshot(), s.writes());
                    resent.add(again);
                    retried.put(id, new Waiting(w.reply(), null, w.sent(), false, -1, w.onLoss(), again, true));
                    streams++;
                } else if (w.key() == null) {
                    failed.add(w);
                    if (w.begins() >= 0) {
                        orphans.put(e.getKey(), w.begins());
                    }
                } else if (now - w.sent() > SETTLE_WITHIN_NANOS) {
                    w.reply().completeExceptionally(new EngineException("link lost: whether the commit was applied"
                            + " is unknown, since it was sent too long ago to be settled by its key"));
                } else {
                    long id = ++next;
                    resent.add(new Settle(id, ClientEngine.WITHIN_MILLIS, w.key()));
                    retried.put(id, new Waiting(w.reply(), w.key(), w.sent(), true, -1, w.onLoss(), null, true));
                    settling++;
                }
            }
            waiting.clear();
            waiting.putAll(retried);
        }
        new ArrayList<>(feeds.values()).forEach(ClientChangefeed::dropped);     // the session's feeds went with it
        failed.forEach(w -> w.reply().completeExceptionally(new EngineException(w.onLoss())));
        this.settles.addAndGet(settling);
        this.resends.addAndGet(streams);
        resent.forEach(this::emit);         // in the order first sent; held by the connect end until it is back
    }
}
