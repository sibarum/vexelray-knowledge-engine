package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.OutcomeUnknown;
import dev.vexelray.knowledge.api.SessionLost;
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
import dev.vexelray.knowledge.wire.Wire;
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
import dev.vexelray.knowledge.wire.HandOver;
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
import dev.vexelray.knowledge.wire.Leave;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Planned;
import dev.vexelray.knowledge.wire.Query;
import dev.vexelray.knowledge.wire.Received;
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
import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.Setting;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.core.Timer;
import dev.vexelray.runtime.link.LinkState;
import sibarum.atchung.Sender;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 * <p><b>A link that drops</b> (C-6, slice 7 plan §6.6) costs a pause. The runtime's connect end tries again with backoff,
 * and this logs in again and names its session, which the server keeps for a while. Requests wait meanwhile, in {@link
 * #waiting}, where each is until it is answered. Once welcomed, every one of them is sent, in the order made and under its
 * number, before any new one; the server does those it had not heard, and repeats its reply to the others. What the
 * connect end itself held for the link, the server leaves out. Every so often it is told which replies came
 * ({@link Received}), so that it need not keep them.
 *
 * <p><b>If the server no longer has the session</b>, a new one is begun:
 * <ul>
 *   <li>the {@link #session} number rises, and a request made for an older one, a transaction's or a cursor's, fails with
 *       {@link SessionLost};</li>
 *   <li>a commit still waiting is asked after by its idempotency key, as a {@link Settle}, and answered with its first
 *       outcome, or refused as not applied;</li>
 *   <li>a micro-commit ({@link Stream}) holds its whole write set, so it is sent again whole, under the same key, and
 *       is applied once: if the first was decided, the server answers the resend as a duplicate, and its caller gets
 *       the first outcome;</li>
 *   <li>what changes nothing, or only as an ID block does, whose loss is a gap, is asked again;</li>
 *   <li>a schema or security change fails as {@link OutcomeUnknown}, unless it was never sent;</li>
 *   <li>a commit sent longer ago than {@link #SETTLE_WITHIN_NANOS} is not settled or resent, since the server forgets
 *       keys after its idempotency window, and fails as unknown.</li>
 * </ul>
 * Changefeeds end with the link, and subscribe again. Only a link closed or refused for good fails everything.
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
    private final Sender<HandOver> handOver;
    private final Timer timer;
    private final String addresses;
    private final Sender<TakeWork> takeWork;
    private final Sender<AskCoverage> askCoverage;
    private final Sender<Received> received;
    private final Sender<Leave> leave;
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

    /** A request waiting for its reply. Guarded by {@link #lock}, but for what is final. */
    private static final class Waiting {
        final Record request;
        final CompletableFuture<Record> reply;
        /** When it was first made. */
        final long made;
        /** Whether it is, or stands for, something sent in a session before. */
        final boolean resent;
        /** Whether it is of one session and ends with it. */
        final boolean bound;
        /** Whether it was given to the connect end, on this connection, and on any. */
        boolean out;
        boolean ever;

        Waiting(Record request, CompletableFuture<Record> reply, long made, boolean resent, boolean bound) {
            this.request = request;
            this.reply = reply;
            this.made = made;
            this.resent = resent;
            this.bound = bound;
        }
    }

    /**
     * Begins given up on with their session, by request id: the transaction each would open. One may have been on its way
     * to the connect end as the session was replaced, and reach the new one, which opens it; its {@link Began} then
     * finds it here, and it is abandoned, so the server holds nothing this client has forgotten.
     */
    private final Map<Long, Long> orphans = new HashMap<>();        // guarded by lock

    private final AtomicLong settles = new AtomicLong();
    private final AtomicLong settledDecided = new AtomicLong();
    private final AtomicLong settledNot = new AtomicLong();
    private final AtomicLong resends = new AtomicLong();
    private final AtomicLong resentDecided = new AtomicLong();
    final AtomicLong resubscribed = new AtomicLong();

    private final Object lock = new Object();
    /** By request id, so in the order made. */
    private final TreeMap<Long, Waiting> waiting = new TreeMap<>();  // guarded by lock
    /** Whether requests go out as they are made; if not, they wait here to be sent in order ({@link #sendWaiting}). */
    private boolean open;                                            // guarded by lock
    /** What the server knows its session by, once it has said, or null. */
    private byte[] name;                                             // guarded by lock
    /** Replies had since the server was last told, and about how many bytes they were. */
    private List<Long> had = new ArrayList<>();                      // guarded by lock
    private long hadBytes;                                           // guarded by lock
    private final AtomicLong resumed = new AtomicLong();

    /** The server is told after this many replies, or this many bytes of them. */
    static final int SAID = 64;
    static final long SAID_BYTES = 64 << 10;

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
                      Sender<TakeWork> takeWork, Sender<AskCoverage> askCoverage, Sender<AskReplicas> askReplicas,
                      Sender<Received> received, Sender<Leave> leave, Sender<HandOver> handOver,
                      @Local Timer timer, @Setting(value = "connect.server.address", def = "") String addresses) {
        this.handOver = handOver;
        this.timer = timer;
        this.addresses = addresses;
        this.received = received;
        this.leave = leave;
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
     * Logs in with {@code credentials}, or as the owner over an in-VM link if null, and again after every reconnect,
     * before anything is sent on it. Answers the role, once the first login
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
            return new Hello(helloId, ClientEngine.WITHIN_MILLIS, OWNER, "", mine());
        }
        exchange = scram.start(entropy);
        return new Hello(helloId, ClientEngine.WITHIN_MILLIS, scram.mechanism(), exchange.first(), mine());
    }

    /** The name of its session, or an empty one to be given one. Called with the lock held. */
    private byte[] mine() {
        return name == null ? new byte[0] : name;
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
        List<Runnable> again = List.of();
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
            if (!w.resumed() && !first) {
                again = newSession();
            }
            first = false;
            name = w.session();
        }
        if (w.resumed()) {
            resumed.incrementAndGet();
        }
        long was = 0;
        synchronized (lock) {
            if (said) {
                said = false;
                was = (System.nanoTime() - awaySince) / 1_000_000;
            }
        }
        if (was != 0) {
            LOG.info("logged in again, " + was + " ms after the link was lost");
        }
        again.forEach(Runnable::run);
        sendWaiting();
        loggedIn.complete(w.role());
    }

    /** Whether no session has been begun yet. */
    private boolean first = true;                                    // guarded by lock

    /** Sends what waits, in the order made, and then lets requests go as they are made. */
    private void sendWaiting() {
        while (true) {
            List<Record> some = new ArrayList<>();
            synchronized (lock) {
                if (!in) {
                    return;
                }
                for (Waiting w : waiting.values()) {
                    if (!w.out && some.size() < SAID) {
                        w.out = true;
                        w.ever = true;
                        some.add(w.request);
                    }
                }
                if (some.isEmpty()) {
                    open = true;
                    return;
                }
            }
            some.forEach(this::emit);
        }
    }

    /** Forgets this connection's login, keeping its ids for a refusal still to be handled. Called with the lock held. */
    private void forgetLogin() {
        in = false;
        open = false;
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
        all.forEach(w -> w.reply.completeExceptionally(x));
        new ArrayList<>(feeds.values()).forEach(f -> f.ended(why));
    }

    // ---- asking ----

    /** The session requests go to now: it rises each time the server no longer has the one before (C-6). */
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
     *                request for a session since lost fails at once.
     */
    public CompletableFuture<Record> send(long session, LongFunction<Record> make) {
        long id;
        Record request;
        boolean go;
        CompletableFuture<Record> reply = new CompletableFuture<>();
        synchronized (lock) {
            if (lost != null) {
                return CompletableFuture.failedFuture(new EngineException("link lost: " + lost));
            }
            if (session != ANY && session != this.session) {
                return CompletableFuture.failedFuture(new SessionLost(LINK_LOST));
            }
            id = ++next;
            request = make.apply(id);
            Waiting w = new Waiting(request, reply, System.nanoTime(), false, session != ANY);
            go = open;
            w.out = go;
            w.ever = go;
            waiting.put(id, w);
        }
        if (go) {
            try {
                emit(request);
            } catch (IllegalArgumentException e) {
                synchronized (lock) {
                    waiting.remove(id);
                }
                throw e;
            }
        }
        return reply;
    }

    /** How often the server gave this client its session back after a dropped link. */
    public long resumed() {
        return resumed.get();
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
            case SessionLost s -> new SessionLost(s.getMessage());
            case NotLeader n -> new NotLeader(n.getMessage(), n.inDoubt());
            case OutcomeUnknown u -> new OutcomeUnknown(u.getMessage());
            default -> new EngineException(x.getMessage());
        };
        if (made.getCause() == null) {
            made.initCause(x);
        }
        return made;
    }

    /** What a request of a session the link has lost fails with. */
    static final String LINK_LOST = "link lost: the server abandoned this transaction with its session";

    private void emit(Record request) {
        switch (request) {
            case Settle r -> settle.send(r);
            case Leave r -> leave.send(r);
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
            case HandOver r -> handOver.send(r);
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

    /**
     * The request {@code reply} answers, or null if none waits for it. Before the server has proved who it is, nothing
     * is taken from it; what was sent then is sent again.
     */
    private Waiting taken(long id, Record reply) {
        Waiting w;
        Received said = null;
        synchronized (lock) {
            if (!in) {
                return null;
            }
            w = waiting.remove(id);
            if (w != null) {
                had.add(id);
                hadBytes += Wire.weight(reply);
                if (had.size() >= SAID || hadBytes >= SAID_BYTES) {
                    long below = waiting.isEmpty() ? next + 1 : waiting.firstKey();
                    said = new Received(++next, ClientEngine.WITHIN_MILLIS, Math.min(below, next),
                            had.stream().filter(i -> i >= below).toList());
                    had = new ArrayList<>();
                    hadBytes = 0;
                }
            }
        }
        if (said != null) {
            received.send(said);
        }
        return w;
    }

    private void complete(long id, Record reply) {
        Waiting w = taken(id, reply);
        if (w != null) {
            if (w.request instanceof Settle && w.resent) {
                settledDecided.incrementAndGet();
            }
            w.reply.complete(reply);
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
        Waiting w = taken(r.id(), r);
        if (w == null) {
            return;
        }
        Streamed reply = r;
        if (w.resent && r.outcome() != null && r.outcome().original() != null) {
            resentDecided.incrementAndGet();
            reply = new Streamed(r.id(), r.key(), r.outcome().original());
        }
        w.reply.complete(reply);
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
                if (Specs.NOT_LEADER.equals(r.kind())) {
                    return;     // it has just ceased to lead, and closes the link: the next address, or this one again
                }
                failLogin("authentication failed: " + r.message());
                return;
            }
        }
        Waiting w = taken(r.id(), r);
        if (w != null) {
            if (w.request instanceof Settle && w.resent && Specs.NOT_APPLIED.equals(r.kind())) {
                settledNot.incrementAndGet();
            }
            w.reply.completeExceptionally(Specs.exception(r));
        }
    }

    /**
     * The link dropped, or ended for good. Dropped, what waits goes on waiting, until it is known whether the session is
     * still there. Ended, everything fails.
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
                all.forEach(w -> w.reply.completeExceptionally(x));
                new ArrayList<>(feeds.values()).forEach(f -> f.ended(why));
            }
            default -> {
            }
        }
    }

    /** A connection made, which logs in before anything is sent on it. */
    private void connected() {
        Hello h;
        boolean missed;
        synchronized (lock) {
            missed = connected;         // of two states heard at once, only the last is told
        }
        if (missed) {
            dropped();
        }
        synchronized (lock) {
            connected = true;
            forgetLogin();
            h = hello();
        }
        if (h != null) {
            hello.send(h);
        }
    }

    /** How long a call may wait for a server before that is said, and until it is said again. */
    private static final java.time.Duration WAITS = java.time.Duration.ofSeconds(5);
    private static final java.time.Duration WAITS_ON = java.time.Duration.ofSeconds(30);

    private static final sibarum.probe.Log LOG = sibarum.probe.Log.of("knowledge.client");

    /** When it was last logged in, and whether a {@link Waited} is due. */
    private long awaySince;                                          // guarded by lock
    private boolean watching;                                        // guarded by lock
    private boolean said;                                            // guarded by lock

    /** Not logged in from now on: has it seen to that this is said if calls wait long. Called with the lock held. */
    private void away() {
        if (!watching) {
            watching = true;
            awaySince = System.nanoTime();
            timer.after(WAITS, Waited.TOPIC, new Waited(0));
        }
    }

    /** Says which calls wait for a server that can be asked, for how long, and where one is looked for. */
    @Subscribe
    public void waited(Waited w) {
        String line = null;
        synchronized (lock) {
            if (in || lost != null) {
                watching = false;
                return;
            }
            long now = System.nanoTime();
            // The first may have been made long before the link was lost.
            long oldest = waiting.isEmpty() ? 0
                    : (now - Math.max(awaySince, waiting.firstEntry().getValue().made)) / 1_000_000;
            java.time.Duration next = waiting.isEmpty() ? WAITS : WAITS.minusMillis(oldest);
            if (oldest >= WAITS.toMillis()) {
                next = WAITS_ON;
                line = waiting.size() + (waiting.size() == 1 ? " call waits" : " calls wait") + " for a server, the first"
                        + " for " + oldest + " ms: " + (connected
                        ? "one has accepted the connection, and has not answered the login"
                        : "none has answered for " + (now - awaySince) / 1_000_000 + " ms at "
                        + addresses.replace(",", " or ") + (addresses.contains(",") ? ", tried in turn" : "")
                        + ". Of several replicas only the one that leads accepts, and a proxy in front of them finds only"
                        + " that one: the servers' logs say which leads, or why none can")
                        + ". Each call fails " + ClientEngine.WITHIN_MILLIS / 1_000 + " s after it was made";
                said = true;
            }
            timer.after(next, Waited.TOPIC, new Waited(w.times() + 1));
        }
        if (line != null) {
            LOG.warn(line);
        }
    }

    /** What has no answer is to be sent again. What was asked of the feeds is not: they ended with the link. */
    private void dropped() {
        List<Waiting> failed = new ArrayList<>();
        synchronized (lock) {
            connected = false;
            away();
            forgetLogin();
            waiting.values().removeIf(w -> {
                w.out = false;
                boolean feeds = w.request instanceof dev.vexelray.knowledge.wire.Subscribe
                        || w.request instanceof Unsubscribe;
                if (feeds) {
                    failed.add(w);
                }
                return feeds;
            });
        }
        new ArrayList<>(feeds.values()).forEach(ClientChangefeed::dropped);
        failed.forEach(w -> w.reply.completeExceptionally(new EngineException(FEED_LOST)));
    }

    /** What a changefeed's request fails with if the link drops before its answer. */
    static final String FEED_LOST = "link lost before the server answered";

    /**
     * The server has begun a new session, and what was open in the last is gone: what waits is made into what the new one
     * can answer, or fails. Called with the lock held; what it answers is to be run without it.
     */
    private List<Runnable> newSession() {
        List<Runnable> tell = new ArrayList<>();
        Map<Long, Waiting> before = new TreeMap<>(waiting);
        waiting.clear();
        had = new ArrayList<>();
        hadBytes = 0;
        session++;
        long now = System.nanoTime();
        before.forEach((old, w) -> {
            boolean late = now - w.made > SETTLE_WITHIN_NANOS;
            byte[] key = switch (w.request) {
                case Commit c when c.key().length > 0 -> c.key();
                case Settle s -> s.key();
                default -> null;
            };
            if (!w.ever && !w.resent && w.bound) {
                tell.add(() -> w.reply.completeExceptionally(new SessionLost(LINK_LOST)));
            } else if (!w.ever && !w.resent) {
                again(w, w.request, false);
            } else if (key != null) {
                if (late) {
                    tell.add(() -> w.reply.completeExceptionally(new OutcomeUnknown("link lost: whether the commit was"
                            + " applied is unknown, since it was sent too long ago to be settled by its key")));
                } else {
                    again(w, new Settle(0, ClientEngine.WITHIN_MILLIS, key), true);
                    settles.incrementAndGet();
                }
            } else if (w.request instanceof Stream s) {
                if (late) {
                    tell.add(() -> w.reply.completeExceptionally(new OutcomeUnknown("link lost: whether the micro-commit"
                            + " was applied is unknown, since it was sent too long ago to be sent again by its key")));
                } else {
                    again(w, s, true);
                    resends.incrementAndGet();
                }
            } else if (!w.bound && !changes(w.request)) {
                again(w, w.request, true);
            } else {
                if (w.request instanceof Begin b) {
                    orphans.put(old, b.txn());
                }
                tell.add(() -> w.reply.completeExceptionally(w.bound ? new SessionLost(LINK_LOST)
                        : new OutcomeUnknown(unknown(w.request))));
            }
        });
        return tell;
    }

    /** {@code w} waits on, for {@code request}, which is of no session, under a new number. Called with the lock held. */
    private void again(Waiting w, Record request, boolean resent) {
        long id = ++next;
        waiting.put(id, new Waiting(numbered(request, id), w.reply, w.made, resent, false));
    }

    /** Whether asking {@code request}, which belongs to no session, twice may do something twice. */
    private static boolean changes(Record request) {
        return request instanceof Alter || request instanceof Register || request instanceof Secure
                || request instanceof EndPriority || request instanceof HandOver;
    }

    private static String unknown(Record request) {
        return "link lost: whether the " + switch (request) {
            case Alter a -> "schema change was applied";
            case Register r -> "registration was applied";
            case Secure s -> "security change was applied";
            case HandOver h -> "lead was handed over";
            default -> "priority transaction was ended";
        } + " is unknown";
    }

    /** {@code request}, which belongs to no session, as request {@code id}. */
    private static Record numbered(Record request, long id) {
        return switch (request) {
            case Settle r -> new Settle(id, r.within(), r.key());
            case Stream r -> new Stream(id, r.within(), r.key(), r.snapshot(), r.writes());
            case Ids r -> new Ids(id, r.within(), r.table(), r.count());
            case Describe r -> new Describe(id, r.within(), r.kind(), r.name());
            case Inspect r -> new Inspect(id, r.within(), r.kind(), r.name());
            case ReadAudit r -> new ReadAudit(id, r.within(), r.from(), r.to());
            case Priorities r -> new Priorities(id, r.within());
            case EndPriority r -> new EndPriority(id, r.within(), r.priority());
            case AskReplicas r -> new AskReplicas(id, r.within());
            case AskCoverage r -> new AskCoverage(id, r.within(), r.space());
            case TakeWork r -> new TakeWork(id, r.within(), r.space(), r.n());
            case Alter r -> new Alter(id, r.within(), r.kind(), r.name(), r.table(), r.column(), r.type(), r.index(), r.check(),
                    r.graph(), r.space(), r.state());
            case Register r -> new Register(id, r.within(), r.tables(), r.graphs(), r.spaces());
            case Secure r -> new Secure(id, r.within(), r.kind(), r.name(), r.other(), r.role(), r.grant(), r.policy(), r.on(),
                    r.life(), r.verifier());
            case dev.vexelray.knowledge.wire.Subscribe r -> new dev.vexelray.knowledge.wire.Subscribe(id, r.within(),
                    r.feed(), r.tables(), r.from(), r.snapshot());
            case Unsubscribe r -> new Unsubscribe(id, r.within(), r.feed());
            case Leave r -> new Leave(id, r.within());
            default -> throw new IllegalStateException("not a request of no session: " + request);
        };
    }

    // ---- leaving ----

    /** How long closing waits for the server to say it has ended the session. */
    static final long LEAVE_MILLIS = 1_000;

    /**
     * Tells the server that this client closes, so that it ends the session now and does not wait for it to come back.
     * Nothing is said while the link is down: then it ends as one whose client is away.
     */
    void leave() {
        synchronized (lock) {
            if (!open) {
                return;
            }
        }
        try {
            await(Done.class, LEAVE_MILLIS, send(id -> new Leave(id, LEAVE_MILLIS)));
        } catch (EngineException e) {
            // the session ends once the server has waited for it, as after a lost link
        }
    }

    /**
     * Gives up on a begin whose answer did not come in time: if it comes after all, the transaction it opened is
     * abandoned, so the server does not hold it for as long as this client lives.
     */
    void forsake(CompletableFuture<Record> begin, long txn) {
        begin.thenAccept(r -> send(id -> new Abandon(id, ClientEngine.WITHIN_MILLIS, txn)));
    }
}
